package io.contentionguard.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.util.PSQLException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class Phase5VerifierIT {
    @TempDir Path temp;

    @Test
    void ordinarySchemaPassesSnapshotAndRejectsDuplicateActiveRow() throws Exception {
        try (var db = Phase1Database.connect()) {
            String schema = initialize(db, true);
            try {
                execute(db, """
                        INSERT INTO courses (course_id,period_id,title,day_of_week,start_time,end_time,location,credits,capacity) VALUES
                        ('C_A',1,'A',1,'09:00','10:00','X',3,5),
                        ('C_B',1,'B',1,'10:00','11:00','X',3,5),
                        ('C_C',2,'C',1,'09:00','10:00','X',3,5);
                        INSERT INTO course_applications (student_id,course_id,status,created_at,decided_at,decided_by) VALUES
                        (2,'C_A','Confirmed','2026-11-01T00:00:00Z','2026-11-02T00:00:00Z',1),
                        (2,'C_B','Confirmed','2026-11-01T00:00:00Z','2026-11-02T00:00:00Z',1),
                        (2,'C_C','Confirmed','2026-11-01T00:00:00Z','2026-11-02T00:00:00Z',1);
                        """);
                var result = checker("clean", schema, 0);
                assertTrue(result.path("passed").asBoolean());
                assertEquals(0, result.path("totalViolations").asLong());
                assertEquals(6, result.path("checks").size());
                for (var row : result.path("checks")) assertTrue(row.path("passed").asBoolean(), row.toString());

                var duplicate = assertThrows(PSQLException.class, () -> execute(db, """
                        INSERT INTO course_applications (student_id,course_id,created_at)
                        VALUES (2,'C_A','2026-11-01T00:00:00Z')
                        """));
                assertEquals("23505", duplicate.getSQLState());
                assertEquals("uq_active_student_course", duplicate.getServerErrorMessage().getConstraint());
                assertTrue(checker("after-23505", schema, 0).path("passed").asBoolean());
            } finally {
                execute(db, "DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void isolatedNegativeFixtureReportsExactViolationsAndBoundedSamples() throws Exception {
        try (var db = Phase1Database.connect()) {
            String schema = initialize(db, false);
            try {
                execute(db, """
                        UPDATE users SET max_credits=3 WHERE user_id=2;
                        INSERT INTO courses (course_id,period_id,title,day_of_week,start_time,end_time,location,credits,capacity) VALUES
                        ('C_CAP',1,'Cap',2,'09:00','10:00','X',1,1),
                        ('C_MON1',1,'Mon1',1,'09:00','10:30','X',2,20),
                        ('C_MON2',1,'Mon2',1,'10:00','11:30','X',2,20),
                        ('C_DUP',1,'Duplicate',3,'09:00','10:00','X',1,20),
                        ('C_WINDOW',1,'Time',3,'09:00','10:00','X',1,20),
                        ('C_AUDIT1',1,'Audit 1',4,'09:00','10:00','X',1,20),
                        ('C_AUDIT2',1,'Audit 2',5,'09:00','10:00','X',1,20),
                        ('C_AUDIT3',1,'Audit 3',6,'09:00','10:00','X',1,20);
                        INSERT INTO course_applications
                            (application_id,student_id,course_id,status,created_at,decided_at,decided_by) VALUES
                        (1,3,'C_CAP','Confirmed','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',1),
                        (2,4,'C_CAP','Confirmed','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',1),
                        (3,2,'C_MON1','Confirmed','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',1),
                        (4,2,'C_MON2','Confirmed','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',1),
                        (5,3,'C_DUP','Pending','2026-11-03T00:00:00Z',NULL,NULL),
                        (6,3,'C_DUP','Pending','2026-11-03T00:00:00Z',NULL,NULL),
                        (7,3,'C_WINDOW','Pending','2026-12-01T00:00:00Z',NULL,NULL),
                        (8,4,'C_WINDOW','Rejected','2026-11-03T00:00:00Z','2026-12-01T00:00:00Z',1),
                        (9,3,'C_AUDIT1','Pending','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',1),
                        (10,4,'C_AUDIT2','Confirmed','2026-11-03T00:00:00Z',NULL,NULL),
                        (11,3,'C_AUDIT3','Rejected','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',2),
                        (12,1,'C_AUDIT3','Rejected','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',1),
                        (13,3,'C_AUDIT3','Dropped','2026-11-04T00:00:00Z','2026-11-03T00:00:00Z',1);
                        INSERT INTO course_applications
                            (application_id,student_id,course_id,status,created_at,decided_at,decided_by)
                        SELECT i,3,'C_AUDIT3','Rejected','2026-11-03T00:00:00Z','2026-11-04T00:00:00Z',2 FROM generate_series(14,20) AS n(i);
                        """);
                var result = checker("negative", schema, 1);
                assertFalse(result.path("passed").asBoolean());
                assertEquals(18, result.path("totalViolations").asLong());
                var expectedCounts = List.of(1L, 1L, 1L, 1L, 2L, 12L);
                var expectedSamples = List.of(List.of("C_CAP"), List.of("2/1/C_MON1/C_MON2/3/4"), List.of("2/1"),
                        List.of("3/C_DUP"), List.of("7", "8"), List.of("10", "11", "12", "13", "14", "15", "16", "17", "18", "19"));
                var checks = result.path("checks");
                assertEquals(6, checks.size());
                for (int i = 0; i < checks.size(); i++) {
                    var row = checks.get(i);
                    assertEquals("I" + (i + 1), row.path("invariant").asText());
                    assertEquals(expectedCounts.get(i).longValue(), row.path("violations").asLong());
                    assertFalse(row.path("passed").asBoolean());
                    var samples = new ArrayList<String>();
                    row.path("sampleKeys").forEach(key -> samples.add(key.asText()));
                    assertEquals(expectedSamples.get(i), samples);
                }
            } finally {
                execute(db, "DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void completeMatrixAndIndependentHttpPulsePassWithCsvEvidence() throws Exception {
        Path root = temp.resolve("experiment output");
        String log = process("matrix", 0, "run", "1", "false", root.toString(), System.getProperty("server.jar"));
        Path run;
        try (var children = Files.list(root)) {
            run = children.findFirst().orElseThrow();
        }
        var summary = csv(run, "adversarial-summary.csv");
        assertEquals(14, summary.size());
        assertTrue(summary.stream().allMatch(row -> row[3].equals("1") && row[4].equals("1")), log);
        assertEquals(3, summary.stream().mapToInt(row -> Integer.parseInt(row[8]) + Integer.parseInt(row[9])).sum());
        assertEquals(1, summary.stream().mapToInt(row -> Integer.parseInt(row[10])).sum());
        for (int i = 0; i < 3; i++) {
            int invariant = i + 12;
            assertEquals(2, summary.stream().mapToInt(row -> Integer.parseInt(row[invariant])).sum());
        }
        assertEquals(28, csv(run, "adversarial-operations.csv").size());
        assertEquals(40, csv(run, "http-b1-operations.csv").size());
        var http = csv(run, "http-b1-verification.csv").getLast();
        assertEquals(List.of("TOTAL", "40", "5", "35"), Arrays.asList(http).subList(4, 8));
        assertEquals(List.of("0", "0", "0", "0", "0", "0", "0", "0", "0"), Arrays.asList(http).subList(10, 19));
        assertEquals(List.of("PASS", "PASS", "PASS", "NOT_VERIFIABLE", "NOT_VERIFIABLE", "3", "7", "30", "27"),
                Arrays.asList(http).subList(19, 28));
        assertTrue(Long.parseLong(http[2]) > 0);
        assertTrue(Integer.parseInt(http[3]) > 0);
        try (var db = Phase1Database.connect(); var statement = db.prepareStatement(
                "SELECT count(*) FROM pg_namespace WHERE nspname = ?")) {
            var names = new ArrayList<>(csv(run, "adversarial-runs.csv").stream().map(row -> row[4]).toList());
            names.add(http[1]);
            for (var schema : names) {
                statement.setString(1, schema);
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1), schema);
                }
            }
        }
    }

    private JsonNode checker(String name, String schema, int status) throws Exception {
        return new ObjectMapper().readTree(process(name, status, "check", schema));
    }

    private String process(String label, int status, String... arguments) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var command = new ArrayList<>(List.of(java, "-jar", System.getProperty("verifier.jar")));
        command.addAll(List.of(arguments));
        Path log = temp.resolve(label + ".log");
        var child = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(50, TimeUnit.SECONDS), label + " timed out");
            String output = Files.readString(log);
            assertEquals(status, child.exitValue(), output);
            return output;
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static List<String[]> csv(Path run, String file) throws Exception {
        return Files.readAllLines(run.resolve(file)).stream().skip(1).map(line -> line.split(",", -1)).toList();
    }

    private static String initialize(Connection db, boolean canonical) throws Exception {
        String schema = "cg_phase5_it_" + UUID.randomUUID().toString().replace("-", "");
        db.setAutoCommit(false);
        try {
            execute(db, "CREATE SCHEMA " + schema);
            db.setSchema(schema);
            String ddl = Phase1Database.sql("schema/001_schema.sql");
            // The isolated negative fixture omits the index. The canonical fixture still exercises actual 23505.
            execute(db, canonical ? ddl : ddl.substring(0, ddl.indexOf("CREATE UNIQUE INDEX uq_active_student_course")));
            execute(db, Phase1Database.sql("indexes/create_group_a.sql"));
            execute(db, """
                    INSERT INTO users (user_id,username,password_hash,full_name,role) VALUES
                    (1,'admin','fixture','Admin','ADMIN'), (2,'s2','fixture','S2','STUDENT'),
                    (3,'s3','fixture','S3','STUDENT'), (4,'s4','fixture','S4','STUDENT');
                    INSERT INTO registration_periods (term_name,start_at,end_at,is_active) VALUES
                    ('Past Term','2026-11-01T00:00:00Z','2026-12-01T00:00:00Z',false),
                    ('Other Term','2026-11-01T00:00:00Z','2026-12-01T00:00:00Z',true);
                    """);
            db.commit();
        } catch (Exception failure) {
            db.rollback();
            throw failure;
        } finally {
            db.setAutoCommit(true);
        }
        return schema;
    }

    private static void execute(Connection db, String sql) throws Exception {
        try (var statement = db.createStatement()) {
            statement.execute(sql);
        }
    }
}
