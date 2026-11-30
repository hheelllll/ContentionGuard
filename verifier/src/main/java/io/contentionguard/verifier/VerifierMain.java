package io.contentionguard.verifier;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

public final class VerifierMain {
    private VerifierMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("check")) {
            InvariantReport result;
            try (var db = Database.open()) {
                db.setReadOnly(true);
                result = InvariantChecker.check(db, args[1]);
            }
            System.out.println(new ObjectMapper().writeValueAsString(result));
            System.exit(result.isPassed() ? 0 : 1);
        }
        if (args.length != 5 || !args[0].equals("run")) {
            throw new IllegalArgumentException("Expected: run REPEATS KEEP_DATA OUTPUT_ROOT SERVER_JAR | check SCHEMA");
        }
        int repeats = Integer.parseInt(args[1]);
        if (repeats < 1) throw new IllegalArgumentException("REPEATS must be positive");
        boolean keepData = Boolean.parseBoolean(args[2]);
        Path jar = Path.of(args[4]).toRealPath();
        String stamp = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now());
        Path out = Files.createTempDirectory(Files.createDirectories(Path.of(args[3])), stamp + "-").toAbsolutePath();
        System.out.println("Phase 5 output: " + out);

        var runs = AdversarialSuite.run(repeats, keepData);
        Results.writeAdversarial(out, runs);
        var http = HttpAdversary.run(jar, out, keepData);
        Results.writeHttp(out, http);
        if (keepData) System.out.println("Retained schemas are in adversarial-runs.csv and http-b1-verification.csv");
        if (runs.stream().anyMatch(run -> !run.matched()) || !http.matched()) {
            throw new IllegalStateException("Unexpected Phase 5 result. Inspect the matched columns and raw operations in " + out);
        }
        System.out.println("Phase 5 completed: " + out);
    }
}
