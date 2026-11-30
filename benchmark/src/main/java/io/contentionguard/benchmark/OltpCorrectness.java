package io.contentionguard.benchmark;

import io.contentionguard.server.transaction.JdbcTransactions;
import io.contentionguard.server.transaction.JdbcTransactions.Probe;
import io.contentionguard.server.transaction.JdbcTransactions.Retry;
import io.contentionguard.server.transaction.JdbcTransactions.Stage;
import io.contentionguard.server.transaction.JdbcTransactions.Strategy;
import io.contentionguard.verifier.AdversarialSuite;
import io.contentionguard.verifier.AdversarialSuite.Scenario;
import io.contentionguard.verifier.Burst;
import io.contentionguard.verifier.Fixture;
import io.contentionguard.verifier.HistoryVerifier;
import io.contentionguard.verifier.InvariantChecker;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import static io.contentionguard.benchmark.OltpOperations.Kind.*;

final class OltpCorrectness {
    private static final Retry RETRY = new Retry(5, 250_000, 4_000_000);

    private OltpCorrectness() {}

    static void run(Path output) throws Exception {
        try (var csv = new Csv(output, "correctness.csv",
                "scenario,strategy,result,write_commits,terminal_results,failed_attempts,snapshot_violations,"
                        + "conservation,effects,i5_history,i6_history")) {
            for (var strategy : Strategy.BASELINES) {
                for (var scenario : List.of(Scenario.A1, Scenario.A2, Scenario.A3)) {
                    try (var fixture = Fixture.forPhase6("correctness")) {
                        var requests = approvals(AdversarialSuite.seed(fixture, scenario));
                        var expected = switch (scenario) {
                            case A1 -> "COURSE_FULL";
                            case A2 -> "TIME_CONFLICT";
                            case A3 -> "CREDIT_LIMIT_EXCEEDED";
                            default -> throw new IllegalArgumentException(scenario.name());
                        };
                        race(csv, scenario.name(), fixture, strategy, RETRY, null, requests, 1, expected, ignored -> {});
                    }
                }
                common(csv, strategy);
            }
            forcedCas(csv, Scenario.A1, Stage.CAS_COURSE, "COURSE_FULL");
            forcedCas(csv, Scenario.A2, Stage.CAS_STUDENT, "TIME_CONFLICT");
            staleRejection(csv);
            for (int maxAttempts : List.of(5, 1)) forcedSsiUpdate(csv, maxAttempts);
            forcedSsiCommit(csv);
            b4Parallel(csv);
            windowAtCutoff(csv);
        }
        System.out.println("Phase 6 correctness gate passed");
    }

    private static void common(Csv csv, Strategy strategy) throws Exception {
        try (var fixture = Fixture.forPhase6("duplicate_apply")) {
            simple(fixture);
            race(csv, "duplicate_apply", fixture, strategy, RETRY, null, List.of(
                    new OltpOperations.Request("A", APPLY, 2, "P6_A", null),
                    new OltpOperations.Request("B", APPLY, 2, "P6_A", null)), 1, "DUPLICATE_APPLICATION", ignored -> {});
        }
        for (var second : List.of(APPROVE, REJECT)) {
            try (var fixture = Fixture.forPhase6("decision_race")) {
                simple(fixture);
                var application = fixture.pending(2, "P6_A");
                race(csv, second == APPROVE ? "duplicate_approval" : "approve_reject", fixture, strategy, RETRY, null,
                        List.of(request("A", APPROVE, application), request("B", second, application)),
                        1, "INVALID_STATE", ignored -> {});
            }
        }
        try (var fixture = Fixture.forPhase6("apply_drop")) {
            simple(fixture);
            fixture.confirmed(2, "P6_A");
            long id = HistoryVerifier.snapshot(fixture.connection(), fixture.schema()).keySet().iterator().next();
            race(csv, "apply_drop", fixture, strategy, RETRY, null, List.of(
                    new OltpOperations.Request("A", APPLY, 3, "P6_A", null),
                    new OltpOperations.Request("B", DROP, 2, "P6_A", id)), 2, "", ignored -> {});
        }
    }

    private static void simple(Fixture fixture) throws SQLException {
        fixture.usersAndWindow(6);
        fixture.course("P6_A", 1, "09:00", "10:00", 3, 20);
        fixture.course("P6_B", 2, "09:00", "10:00", 3, 20);
    }

    private static void forcedCas(Csv csv, Scenario scenario, Stage stage, String rejected) throws Exception {
        try (var fixture = Fixture.forPhase6("cas")) {
            var requests = approvals(AdversarialSuite.seed(fixture, scenario));
            var initial = snapshot(fixture);
            var results = orderedAfterValidation(fixture, Strategy.B2, RETRY, requests,
                    resources -> matches(resources, requests.getLast()));
            var loser = results.getLast();
            require(loser.observation().attempts().size() == 2, "OCC did not retry " + loser);
            var failed = loser.observation().attempts().getFirst();
            require(failed.stage() == stage && failed.reason().equals("OCC_VERSION_CONFLICT") && !failed.committed(),
                    "Expected OCC conflict at " + stage + ", got " + failed);
            require(rejected.equals(loser.reason()), "Retry did not see new business state " + loser);
            String winnerCourse = requests.getFirst().course();
            String loserCourse = requests.getLast().course();
            require(version(fixture, "courses", "course_id", winnerCourse) == 1, "Winning course version differs");
            require(version(fixture, "courses", "course_id", loserCourse) == (stage == Stage.CAS_STUDENT ? 0 : 1),
                    "Course CAS increment leaked or rejection wrote a version");
            require(version(fixture, "users", "user_id", requests.getFirst().student()) == 1,
                    "Winning student version differs");
            if (stage == Stage.CAS_COURSE) require(version(fixture, "users", "user_id", requests.getLast().student()) == 0,
                    "Losing student version changed");
            verify(csv, stage.name(), fixture, Strategy.B2, initial, results, 1, rejected);
        }
    }

    private static void staleRejection(Csv csv) throws Exception {
        try (var fixture = Fixture.forPhase6("recheck")) {
            simple(fixture);
            fixture.confirmed(2, "P6_A");
            var initial = snapshot(fixture);
            long id = initial.keySet().iterator().next();
            var rejection = new CountDownLatch(1);
            var dropped = new CountDownLatch(1);
            Probe probe = (stage, resources, attempt) -> {
                if (stage == Stage.RECHECK && attempt == 1) {
                    rejection.countDown();
                    await(dropped);
                }
            };
            try (var pool = OltpDatabase.pool(fixture.schema(), 4);
                 var tx = JdbcTransactions.experiment(pool, fixture.schema(), Strategy.B2, RETRY, 8, probe);
                 var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var operations = new OltpOperations(tx, Fixture.ADMIN);
                var apply = executor.submit(() -> operations.execute(new OltpOperations.Request("A", APPLY, 2, "P6_A", null)));
                try {
                    await(rejection);
                    var drop = operations.execute(new OltpOperations.Request("B", DROP, 2, "P6_A", id));
                    require(drop.committed(), "Concurrent drop failed " + drop);
                    dropped.countDown();
                    var reapplied = apply.get(10, TimeUnit.SECONDS);
                    var first = reapplied.observation().attempts().getFirst();
                    require(first.stage() == Stage.RECHECK && first.reason().equals("OCC_VERSION_CONFLICT")
                            && reapplied.committed(), "Stale OCC rejection was not retried " + reapplied);
                    require(version(fixture, "courses", "course_id", "P6_A") == 2
                            && version(fixture, "users", "user_id", 2L) == 2, "Rejected attempt updated versions");
                    verify(csv, "READ_ONLY_RECHECK", fixture, Strategy.B2, initial, List.of(reapplied, drop), 2, "");
                } finally {
                    dropped.countDown();
                }
            }
        }
    }

    private static void forcedSsiUpdate(Csv csv, int maxAttempts) throws Exception {
        try (var fixture = Fixture.forPhase6("ssi_update")) {
            simple(fixture);
            var target = fixture.pending(2, "P6_A");
            var initial = snapshot(fixture);
            var requests = List.of(request("A", APPROVE, target), request("B", APPROVE, target));
            // In this one-row race, the second caller takes the same snapshot before the first commits.
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var results = orderedAfterValidation(fixture, Strategy.B3, new Retry(maxAttempts, 250_000, 4_000_000),
                    requests, ignored -> calls.incrementAndGet() == 2);
            var failed = results.getLast().observation().attempts().getFirst();
            require(failed.stage() == Stage.UPDATE && "40001".equals(failed.sqlState()), "Expected real SSI UPDATE abort " + failed);
            String outcome = maxAttempts > 1 ? "INVALID_STATE" : "RETRY_EXHAUSTED";
            verify(csv, maxAttempts > 1 ? "SSI_UPDATE_RETRY" : "SSI_EXHAUSTION", fixture, Strategy.B3,
                    initial, results, 1, outcome);
        }
    }

    private static void forcedSsiCommit(Csv csv) throws Exception {
        try (var fixture = Fixture.forPhase6("ssi_commit")) {
            var requests = approvals(AdversarialSuite.seed(fixture, Scenario.A2));
            var check = new CyclicBarrier(2);
            var commit = new CyclicBarrier(2);
            race(csv, "SSI_COMMIT_RETRY", fixture, Strategy.B3, RETRY, (stage, resources, attempt) -> {
                if (attempt == 1 && stage == Stage.CHECK) await(check);
                if (attempt == 1 && stage == Stage.COMMIT) await(commit);
            }, requests, 1, "TIME_CONFLICT", results -> {
                require(results.stream().flatMap(result -> result.observation().attempts().stream())
                        .anyMatch(attempt -> attempt.stage() == Stage.COMMIT && "40001".equals(attempt.sqlState())),
                        "Expected real SSI COMMIT abort " + results);
            });
        }
    }

    private static List<OltpOperations.Result> orderedAfterValidation(Fixture fixture, Strategy strategy, Retry retry,
            List<OltpOperations.Request> requests, Predicate<JdbcTransactions.Resources> shouldWait) throws Exception {
        var ready = new CountDownLatch(1);
        var firstDone = new CountDownLatch(1);
        var bothRead = new CyclicBarrier(2);
        Probe probe = (stage, resources, attempt) -> {
            if (stage == Stage.CHECK && attempt == 1) {
                boolean second = shouldWait.test(resources);
                if (!second) ready.countDown();
                await(bothRead);
                if (second) await(firstDone);
            }
        };
        try (var pool = OltpDatabase.pool(fixture.schema(), 4);
             var tx = JdbcTransactions.experiment(pool, fixture.schema(), strategy, retry, 8, probe);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var operations = new OltpOperations(tx, Fixture.ADMIN);
            var first = executor.submit(() -> {
                try {
                    return operations.execute(requests.getFirst());
                } finally {
                    firstDone.countDown();
                    ready.countDown();
                }
            });
            await(ready);
            var second = executor.submit(() -> operations.execute(requests.getLast()));
            return List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
    }

    private static void b4Parallel(Csv csv) throws Exception {
        try (var fixture = Fixture.forPhase6("b4_dispatch")) {
            simple(fixture);
            var first = fixture.pending(2, "P6_A");
            var same = fixture.pending(3, "P6_A");
            var other = fixture.pending(4, "P6_B");
            var initial = snapshot(fixture);
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var serialReached = new CountDownLatch(1);
            try (var pool = OltpDatabase.pool(fixture.schema(), 2);
                 var tx = JdbcTransactions.experiment(pool, fixture.schema(), Strategy.B4, RETRY, 8,
                         (stage, resources, attempt) -> {
                             if (stage == Stage.CHECK && resources.student() == 2) {
                                 locked.countDown();
                                 await(release);
                             }
                             if (stage == Stage.CHECK && resources.student() == 3) serialReached.countDown();
                         });
                 var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var ops = new OltpOperations(tx, Fixture.ADMIN);
                var a = executor.submit(() -> ops.execute(request("A", APPROVE, first)));
                try {
                    await(locked);
                    var b = executor.submit(() -> ops.execute(request("B", APPROVE, same)));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (tx.maximumQueueWaiting() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
                    require(tx.maximumQueueWaiting() == 1 && pool.getHikariPoolMXBean().getActiveConnections() == 1,
                            "B4 held a connection while queued or failed to enqueue");
                    var c = executor.submit(() -> ops.execute(request("C", APPROVE, other)));
                    var cResult = c.get(3, TimeUnit.SECONDS);
                    require(cResult.committed() && serialReached.getCount() == 1 && !a.isDone() && !b.isDone(),
                            "B4 did not allow an unrelated course to commit while the first was held");
                    release.countDown();
                    var results = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS), cResult);
                    for (var result : results) require(result.observation().attempts().size() == 1
                            && result.lastAttempt().physical() && result.lastAttempt().committed(),
                            "B4 did not commit one independent transaction per request");
                    verify(csv, "B4_PARALLEL_LANES", fixture, Strategy.B4, initial, results, 3, "");
                } finally {
                    release.countDown();
                }
            }
        }
    }

    private static void windowAtCutoff(Csv csv) throws Exception {
        try (var fixture = Fixture.forPhase6("window_audit")) {
            simple(fixture);
            var target = fixture.pending(2, "P6_A");
            var initial = snapshot(fixture);
            var db = fixture.connection();
            try (var pool = OltpDatabase.pool(fixture.schema(), 2)) {
                var cutoff = LabDatabase.list(db, """
                        UPDATE registration_periods SET end_at = clock_timestamp() + interval '750 milliseconds'
                        RETURNING end_at
                        """, row -> row.getObject(1, java.time.OffsetDateTime.class)).getFirst();
                try (var tx = JdbcTransactions.experiment(pool, fixture.schema(), Strategy.B1, RETRY, 8,
                        (stage, resources, attempt) -> {
                            if (stage == Stage.CHECK) LabDatabase.list(db, """
                                    SELECT pg_sleep((greatest(0, extract(epoch FROM ? - clock_timestamp())) + 0.025)::double precision)
                                    """, row -> row.getString(1), cutoff);
                        })) {
                    var result = new OltpOperations(tx, Fixture.ADMIN).execute(request("A", APPROVE, target));
                    require(result.committed() && LabDatabase.list(db, "SELECT clock_timestamp() >= ?", r -> r.getBoolean(1),
                            cutoff).getFirst(), "Approval did not finish after the cutoff " + result);
                    verify(csv, "WINDOW_AUDIT_AT_CUTOFF", fixture, Strategy.B1, initial, List.of(result), 1, "");
                }
            }
        }
    }

    private static long version(Fixture fixture, String table, String key, Object id) throws SQLException {
        return LabDatabase.list(fixture.connection(), "SELECT version FROM " + table + " WHERE " + key + " = ?",
                rs -> rs.getLong(1), id).getFirst();
    }

    private static List<OltpOperations.Request> approvals(List<Fixture.Target> targets) {
        return List.of(request("A", APPROVE, targets.getFirst()), request("B", APPROVE, targets.getLast()));
    }

    private static OltpOperations.Request request(String id, OltpOperations.Kind kind, Fixture.Target target) {
        return new OltpOperations.Request(id, kind, target.studentId(), target.courseId(), target.applicationId());
    }

    private static boolean matches(JdbcTransactions.Resources resources, OltpOperations.Request request) {
        return resources.student() == request.student() && resources.course().equals(request.course());
    }

    private static java.util.Map<Long, HistoryVerifier.ApplicationRow> snapshot(Fixture fixture) throws SQLException {
        return HistoryVerifier.snapshot(fixture.connection(), fixture.schema());
    }

    @FunctionalInterface
    private interface Assertion { void check(List<OltpOperations.Result> results); }

    private static void race(Csv csv, String name, Fixture fixture, Strategy strategy, Retry retry, Probe probe,
                             List<OltpOperations.Request> requests, int commits, String rejected, Assertion assertion)
            throws Exception {
        var initial = snapshot(fixture);
        try (var source = OltpDatabase.pool(fixture.schema(), 4);
             var tx = JdbcTransactions.experiment(source, fixture.schema(), strategy, retry, 8, probe)) {
            var operations = new OltpOperations(tx, Fixture.ADMIN);
            var tasks = new ArrayList<java.util.concurrent.Callable<OltpOperations.Result>>();
            for (var request : requests) tasks.add(() -> operations.execute(request));
            var results = Burst.run(tasks);
            assertion.check(results);
            verify(csv, name, fixture, strategy, initial, results, commits, rejected);
        }
    }

    private static void verify(Csv csv, String name, Fixture fixture, Strategy strategy,
                               java.util.Map<Long, HistoryVerifier.ApplicationRow> initial,
                               List<OltpOperations.Result> results, int commits, String rejected)
            throws SQLException, IOException {
        var history = HistoryVerifier.verify(initial, snapshot(fixture), results.stream().map(OltpOperations.Result::history).toList());
        var invariant = InvariantChecker.check(fixture.connection(), fixture.schema());
        var actual = results.stream().filter(r -> !r.committed()).map(r ->
                r.outcome().equals("BUSINESS_REJECTED") ? r.reason() : r.outcome()).toList();
        var failures = results.stream().flatMap(r -> r.observation().attempts().stream()).filter(a -> !a.committed())
                .map(a -> a.stage() + ":" + a.reason() + (a.sqlState() == null ? "" : ":" + a.sqlState())).toList();
        boolean auditMatches = results.stream().filter(OltpOperations.Result::committed)
                .map(OltpOperations.Result::history).allMatch(operation -> switch (operation.action()) {
                    case APPLY -> operation.window().checkedAt().equals(operation.after().createdAt());
                    case APPROVE, REJECT -> operation.window().checkedAt().equals(operation.after().decidedAt());
                    case DROP, LOCK -> true;
                });
        boolean passed = invariant.isPassed() && history.isPassed() && auditMatches
                && actual.equals(java.util.Collections.nCopies(results.size() - commits, rejected));
        csv.row(name, strategy, passed ? "PASS" : "FAIL", results.size() - actual.size(), String.join("|", actual),
                String.join("|", failures), invariant.getTotalViolations(), history.conservation(), history.effects(),
                history.i5History(), history.i6History());
        require(passed, name + " " + strategy + " expected " + commits + " commits and " + rejected
                + ", got " + results + " / " + history.issues() + " / " + invariant);
    }

    private static void await(CountDownLatch latch) throws SQLException {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new TimeoutException("latch");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new SQLException("Correctness coordination interrupted", error);
        } catch (TimeoutException error) {
            throw new SQLException("Correctness coordination timed out", error);
        }
    }

    private static void await(CyclicBarrier barrier) throws SQLException {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new SQLException("Correctness coordination interrupted", error);
        } catch (BrokenBarrierException | TimeoutException error) {
            throw new SQLException("Correctness coordination failed", error);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
