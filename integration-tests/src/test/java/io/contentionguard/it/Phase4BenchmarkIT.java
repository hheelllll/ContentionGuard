package io.contentionguard.it;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class Phase4BenchmarkIT {
    private static final Set<String> REQUIRED = Set.of("users_pkey", "users_username_key", "registration_periods_pkey",
            "registration_periods_term_name_key", "courses_pkey", "course_applications_pkey", "uq_active_student_course");
    private static final Set<String> GROUP_A = Set.of("idx_applications_course_status", "idx_applications_student_status");
    private static final Set<String> GROUP_B = Set.of("idx_applications_confirmed_student", "idx_applications_pending_course");

    @TempDir
    Path temp;

    @Test
    void smallMatrixIsRepeatableAndIsolated() throws Exception {
        try (var db = Phase1Database.connect()) {
            String before = publicSnapshot(db);
            Path first = benchmark("cleaned run", false);
            var dataset = dataset(first);
            assertEquals("1000,5,100,2,10000", String.join(",", List.of(dataset).subList(5, 10)));
            int totalByState = 0;
            for (int state = 10; state <= 13; state++) {
                int count = Integer.parseInt(dataset[state]);
                assertTrue(count > 0);
                totalByState += count;
            }
            assertEquals(10_000, totalByState);
            assertTrue(Integer.parseInt(dataset[15]) > 0);
            assertEquals(List.of("0", "0", "0", "0", "0", "0"), List.of(dataset).subList(25, 31));
            assertEquals(0, schemas(db, dataset[4]));

            Path second = benchmark("retained run", true);
            var replay = dataset(second);
            String schema = replay[4];
            assertTrue(schema.matches("cg_phase4_small_[a-f0-9]{12}"));
            try {
                assertEquals(dataset[24], replay[24], "Full dataset digest must be repeatable");
                assertEquals(withoutRunId(first.resolve("query-parameters.csv")),
                        withoutRunId(second.resolve("query-parameters.csv")));
                assertEquals(1, schemas(db, schema));
                assertEquals(10_000, scalar(db, "SELECT count(*) FROM " + schema + ".course_applications"));
                assertEquals(REQUIRED, indexNames(db, schema));
                verifyFiles(first);
                assertEquals(before, publicSnapshot(db));
            } finally {
                try (var statement = db.createStatement()) {
                    statement.execute("DROP SCHEMA " + schema + " CASCADE");
                }
            }
            assertEquals(0, schemas(db, schema));
        }
    }

    private Path benchmark(String name, boolean keep) throws Exception {
        Path root = temp.resolve(name);
        Path log = temp.resolve(name + ".log");
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var child = new ProcessBuilder(java, "-jar", System.getProperty("benchmark.jar"), "SMALL", "42",
                "2026-11-25", root.toString(), Boolean.toString(keep))
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(40, TimeUnit.SECONDS), name + " timed out");
            assertEquals(0, child.exitValue(), () -> readLog(log));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
        try (var files = Files.list(root)) {
            return files.findFirst().orElseThrow();
        }
    }

    private static String readLog(Path path) {
        try {
            return Files.readString(path);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String[] dataset(Path run) throws Exception {
        var file = Files.readAllLines(run.resolve("dataset-summary.csv"));
        assertEquals(2, file.size());
        return file.getLast().split(",", -1);
    }

    private static List<String> withoutRunId(Path path) throws Exception {
        return Files.readAllLines(path).stream().skip(1).map(line -> line.substring(line.indexOf(',') + 1)).toList();
    }

    private static void verifyFiles(Path run) throws Exception {
        var indexes = new HashMap<String, Set<String>>();
        for (String line : withoutRunId(run.resolve("index-sizes.csv"))) {
            var fields = line.split(",");
            indexes.computeIfAbsent(fields[1], key -> new HashSet<>()).add(fields[3]);
            assertTrue(Long.parseLong(fields[4]) > 0);
        }
        assertEquals(Map.of("IDX0", REQUIRED, "IDX1", with(GROUP_A), "IDX2", with(GROUP_B), "IDX3", with(GROUP_A, GROUP_B)),
                indexes);

        var checksums = new HashMap<String, String>();
        var summary = withoutRunId(run.resolve("query-summary.csv"));
        assertEquals(52, summary.size());
        for (String line : summary) {
            var r = line.split(",", -1);
            assertEquals("10", r[5]);
            assertTrue(r[16].matches("[a-f0-9]{64}"), line);
            assertEquals(r[16], checksums.computeIfAbsent(r[3] + "/" + r[4], key -> r[16]));
            assertTrue(Files.isRegularFile(run.resolve(r[19])));
        }
        assertEquals(13, checksums.size());

        var primary = withoutRunId(run.resolve("query-measurements.csv")).stream()
                .map(line -> line.split(",", -1)).filter(row -> row[7].equals("primary")).toList();
        assertEquals(520, primary.size());
        var sample = primary.getFirst();
        var plan = new ObjectMapper().readTree(run.resolve(sample[13]).toFile()).get(0);
        assertEquals(Double.parseDouble(sample[8]), plan.required("Planning Time").asDouble());
        assertEquals(Double.parseDouble(sample[9]), plan.required("Execution Time").asDouble());
        assertEquals(Long.parseLong(sample[10]), plan.required("Plan").path("Shared Hit Blocks").asLong());
        assertEquals(Long.parseLong(sample[11]), plan.required("Plan").path("Shared Read Blocks").asLong());
        assertTrue(Files.readAllLines(run.resolve("plan-nodes.csv")).stream()
                .anyMatch(line -> line.startsWith(sample[13] + ",0,")));
        var xml = DocumentBuilderFactory.newInstance().newDocumentBuilder();
        for (String chart : List.of("query-times.svg", "scale-growth.svg", "speedup.svg", "index-storage.svg")) {
            assertEquals("svg", xml.parse(run.resolve("charts").resolve(chart).toFile()).getDocumentElement().getTagName());
        }
    }

    @SafeVarargs
    private static Set<String> with(Set<String>... additional) {
        var names = new HashSet<>(REQUIRED);
        for (var group : additional) names.addAll(group);
        return names;
    }

    private static Set<String> indexNames(Connection db, String schema) throws Exception {
        try (var statement = db.prepareStatement("SELECT indexname FROM pg_indexes WHERE schemaname = ?")) {
            statement.setString(1, schema);
            try (var rows = statement.executeQuery()) {
                var names = new HashSet<String>();
                while (rows.next()) names.add(rows.getString(1));
                return names;
            }
        }
    }

    private static long schemas(Connection db, String schema) throws Exception {
        return scalar(db, "SELECT count(*) FROM pg_namespace WHERE nspname = ?", schema);
    }

    private static long scalar(Connection db, String sql, String... args) throws Exception {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setString(i + 1, args[i]);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }
    }

    private static String publicSnapshot(Connection db) throws Exception {
        try (var statement = db.createStatement();
             var rows = statement.executeQuery("""
                     SELECT COALESCE(string_agg(relname || ':' || pg_relation_size(c.oid), ',' ORDER BY relname), '')
                     FROM pg_class AS c JOIN pg_namespace AS n ON n.oid = c.relnamespace
                     WHERE n.nspname = 'public' AND c.relkind = 'r'
                     """)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }
}
