package io.contentionguard.it;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class Phase7BatchIT {
    @TempDir Path output;

    @Test
    void executableBenchmarkConfirmsBatchGateAndPhysicalTransactionCounts() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path log = output.resolve("phase7.log");
        var process = new ProcessBuilder(java.toString(), "-cp", System.getProperty("benchmark.jar"),
                "io.contentionguard.benchmark.OltpBenchmark", "BatchTest", output.resolve("runs").toString(),
                "42", "1", "false", "SMALL", "80", "B1", "W1", "32", "1.2", "8", "CAUTIOUS")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(50, TimeUnit.SECONDS), "Phase 7 benchmark timed out");
            assertEquals(0, process.exitValue(), () -> read(log));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
        Path run;
        try (var runs = Files.list(output.resolve("runs"))) {
            run = runs.findFirst().orElseThrow();
        }
        var gate = Files.readAllLines(run.resolve("batch-correctness.csv"));
        assertEquals(28, gate.size());
        assertTrue(gate.stream().anyMatch(line -> line.contains("deferred_commit_failure,PASS") && line.contains("23503")));
        assertTrue(gate.stream().anyMatch(line -> line.contains("lost_commit_acknowledgement,PASS")
                && line.contains("UNKNOWN_COMMIT_OUTCOME")));
        var summary = Files.readAllLines(run.resolve("raw/benchmark-summary.csv"));
        var names = List.of(summary.getFirst().split(",", -1));
        assertEquals(4, summary.size());
        for (var row : summary.subList(1, summary.size())) {
            var values = List.of(row.split(",", -1));
            assertEquals("PASS", values.get(names.indexOf("snapshot")));
            assertEquals("PASS", values.get(names.indexOf("effects")));
            String runId = values.getFirst();
            try (var zip = new GZIPInputStream(Files.newInputStream(run.resolve("raw/" + runId + "-attempts.csv.gz")))) {
                var traces = new String(zip.readAllBytes(), UTF_8).lines().toList();
                var fields = List.of(traces.getFirst().split(",", -1));
                int tx = fields.indexOf("physical_transaction_id");
                int action = fields.indexOf("stage");
                int position = fields.indexOf("batch_position");
                var physical = new HashMap<String, Integer>();
                for (var trace : traces.subList(1, traces.size())) {
                    var cells = trace.split(",", -1);
                    if (!cells[action].equals("READ")) {
                        assertFalse(cells[tx].isEmpty());
                        physical.merge(cells[tx], 1, Integer::sum);
                        if (values.get(names.indexOf("strategy")).startsWith("P1-")) assertFalse(cells[position].isEmpty());
                    }
                }
                assertEquals(Integer.parseInt(values.get(names.indexOf("write_attempts"))), physical.size());
                assertEquals(24, physical.values().stream().mapToInt(Integer::intValue).sum());
            }
        }
        String schema = Files.readAllLines(run.resolve("dataset.csv")).get(1).split(",")[3];
        try (var db = Phase1Database.connect();
             var lookup = db.prepareStatement("SELECT count(*) FROM pg_namespace WHERE nspname = ?")) {
            lookup.setString(1, schema);
            try (var rows = lookup.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }
}
