package io.contentionguard.it;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class Phase6OltpIT {
    @TempDir
    Path temp;

    @Test
    void productionStrategiesAndSmallBenchmarkVerifyWithoutChangingDemoData() throws Exception {
        try (var db = Phase1Database.connect()) {
            String baseline = publicFingerprint(db);
            Path first = run("Test", "all strategies");
            var tests = Files.readAllLines(first.resolve("correctness.csv"));
            assertEquals(37, tests.size());
            for (var line : tests.subList(1, tests.size())) assertEquals("PASS", line.split(",")[2], line);
            assertTrue(tests.stream().anyMatch(line -> line.startsWith("CAS_STUDENT,B2,PASS") && line.contains("OCC_VERSION_CONFLICT")));
            assertTrue(tests.stream().anyMatch(line -> line.startsWith("SSI_UPDATE_RETRY,B3,PASS") && line.contains("UPDATE:SERIALIZATION_FAILURE:40001")));
            assertTrue(tests.stream().anyMatch(line -> line.startsWith("SSI_COMMIT_RETRY,B3,PASS") && line.contains("COMMIT:SERIALIZATION_FAILURE:40001")));
            assertTrue(tests.stream().anyMatch(line -> line.startsWith("WINDOW_AUDIT_AT_CUTOFF,B1,PASS")));
            assertTrue(tests.stream().anyMatch(line -> line.startsWith("SSI_EXHAUSTION,B3,PASS") && line.contains("RETRY_EXHAUSTED")));
            Path second = run("Single", "reproducibility");
            var one = dataset(first);
            var two = dataset(second);
            assertEquals(one[4], two[4], "Initial dataset hash");
            assertEquals(0, schemaCount(db, one[3]));
            assertEquals(0, schemaCount(db, two[3]));
            assertEquals(publicFingerprint(db), baseline);
            assertEquals(Files.readAllLines(first.resolve("workload-summary.csv")),
                    Files.readAllLines(second.resolve("workload-summary.csv")));

            var summary = Files.readAllLines(first.resolve("raw/benchmark-summary.csv"));
            assertEquals(5, summary.size());
            var header = Arrays.asList(summary.getFirst().split(","));
            for (var line : summary.subList(1, summary.size())) {
                var cells = line.split(",");
                assertEquals("60", cells[header.indexOf("requests")]);
                assertEquals("PASS", cells[header.indexOf("snapshot")]);
                assertEquals("PASS", cells[header.indexOf("conservation")]);
                assertEquals("PASS", cells[header.indexOf("effects")]);
                assertEquals("PASS", cells[header.indexOf("i6_history")]);
                assertEquals("42", cells[header.indexOf("read_attempts")]);
                String run = cells[0];
                var history = gzip(first.resolve("raw").resolve(run + "-attempts.csv.gz"));
                assertTrue(history.getFirst().contains("validation_time"));
                assertTrue(history.size() >= 61);
                assertEquals(61, gzip(first.resolve("raw").resolve(run + "-requests.csv.gz")).size());
            }
        }
    }

    private Path run(String mode, String folder) throws Exception {
        Path log = temp.resolve(folder + ".log");
        Path out = temp.resolve(folder);
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var child = new ProcessBuilder(java, "-cp", System.getProperty("benchmark.jar"),
                "io.contentionguard.benchmark.OltpBenchmark", mode, out.toString(), "42", "1",
                "false", "SMALL", "60", "B2", "W4", "4", "1.2")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(35, TimeUnit.SECONDS), folder + " timed out");
            assertEquals(0, child.exitValue(), () -> readLog(log));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
        try (var paths = Files.list(out)) {
            return paths.findFirst().orElseThrow();
        }
    }

    private static String readLog(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private static String[] dataset(Path output) throws Exception {
        return Files.readAllLines(output.resolve("dataset.csv")).get(1).split(",");
    }

    private static List<String> gzip(Path path) throws Exception {
        try (var data = new GZIPInputStream(Files.newInputStream(path))) {
            return new String(data.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
    }

    private static int schemaCount(Connection db, String schema) throws Exception {
        try (var select = db.prepareStatement("SELECT count(*) FROM pg_namespace WHERE nspname = ?")) {
            select.setString(1, schema);
            try (var rows = select.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static String publicFingerprint(Connection db) throws Exception {
        try (var statement = db.createStatement(); var rows = statement.executeQuery("""
                SELECT md5(concat(
                    (SELECT string_agg(t::text, ',' ORDER BY user_id) FROM public.users t),
                    (SELECT string_agg(t::text, ',' ORDER BY period_id) FROM public.registration_periods t),
                    (SELECT string_agg(t::text, ',' ORDER BY course_id) FROM public.courses t),
                    (SELECT string_agg(t::text, ',' ORDER BY application_id) FROM public.course_applications t)))
                """)) {
            rows.next();
            return rows.getString(1);
        }
    }
}
