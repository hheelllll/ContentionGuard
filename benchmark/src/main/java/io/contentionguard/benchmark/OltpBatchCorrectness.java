package io.contentionguard.benchmark;

import io.contentionguard.common.ApiDtos.Status;
import io.contentionguard.server.transaction.BatchPolicy;
import io.contentionguard.server.transaction.JdbcTransactions;
import io.contentionguard.server.transaction.JdbcTransactions.BatchProbe;
import io.contentionguard.server.transaction.JdbcTransactions.PhysicalOutcome;
import io.contentionguard.server.transaction.JdbcTransactions.Stage;
import io.contentionguard.server.transaction.JdbcTransactions.Strategy;
import io.contentionguard.verifier.Fixture;
import io.contentionguard.verifier.HistoryVerifier;
import io.contentionguard.verifier.InvariantChecker;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static io.contentionguard.benchmark.OltpOperations.Kind.*;

final class OltpBatchCorrectness {
    record Configuration(Strategy strategy, Supplier<BatchPolicy> policy, String profile) {
        Configuration(Strategy strategy, Supplier<BatchPolicy> policy) { this(strategy, policy, ""); }
    }
    private static final JdbcTransactions.Retry SINGLE = new JdbcTransactions.Retry(1, 0, 0);

    @FunctionalInterface
    private interface BeforeRelease { void run(OltpOperations operations) throws Exception; }

    private record Evidence(List<OltpOperations.Result> work, HistoryVerifier.Report history,
                            Map<Long, HistoryVerifier.ApplicationRow> finalRows) {}

    private OltpBatchCorrectness() {}

    static void run(Path output, List<Configuration> configs) throws Exception {
        try (var csv = new Csv(output, "batch-correctness.csv",
                "strategy,scenario,result,profile,logical_successes,physical_batch_ids,batch_outcomes,sqlstates,conservation,effects,i5,i6")) {
            for (var config : configs) {
                competition(csv, config, "last_seat");
                competition(csv, config, "timetable");
                competition(csv, config, "credits_and_ordered_students");
                sameRow(csv, config, "duplicate_apply");
                sameRow(csv, config, "duplicate_approval");
                sameRow(csv, config, "approve_reject");
                mixed(csv, config);
                dropBeforeApproval(csv, config);
                continuedWindow(csv, config);
                fault(csv, config, "mid_batch_sql", "22012");
                fault(csv, config, "deferred_commit_failure", "23503");
                fault(csv, config, "lost_commit_acknowledgement", "08006");
                fairness(csv, config);
            }
            var baseline = sizeOne(Strategy.B4, null);
            var singleton = sizeOne(Strategy.P1_FIXED, BatchPolicy.fixed(1));
            require(baseline.equals(singleton), "Batch size one changed B4 results " + baseline + " vs " + singleton);
            csv.row("B4/P1-Fixed", "size_one_equivalence", "PASS", "", 2, "", "", "", "PASS", "PASS", "PASS", "PASS");
        }
        System.out.println("Phase 7 batch correctness gate passed (" + (configs.size() * 13 + 1) + " cases)");
    }

    private static void competition(Csv csv, Configuration configuration, String scenario) throws Exception {
        try (var fixture = Fixture.forPhase7(scenario)) {
            fixture.usersAndWindow(12);
            if (scenario.equals("last_seat")) {
                course(fixture, "C", 1, 1, 3);
                var work = List.of(approve("a", fixture.pending(2, "C")), approve("b", fixture.pending(3, "C")));
                var result = queued(fixture, configuration, work, null, null, new AtomicBoolean());
                checkSameBatch(result, 2);
                require(result.work.getFirst().committed() && result.work.getLast().reason().equals("COURSE_FULL"),
                        "Expected first approval and COURSE_FULL in one batch");
                report(csv, configuration, scenario, result, 1, true);
                return;
            }

            boolean credit = scenario.startsWith("credits");
            course(fixture, "A", credit ? 2 : 1, 10, 3);
            course(fixture, "B", credit ? 3 : 1, 10, 3);
            if (credit) {
                course(fixture, "BASE12", 4, 10, 12);
                course(fixture, "BASE3", 5, 10, 3);
                for (long student : List.of(2L, 3L)) {
                    fixture.confirmed(student, "BASE12");
                    fixture.confirmed(student, "BASE3");
                }
            }
            // Opposite arrival order on the same two student IDs exercises the SQL lock ordering.
            var work = List.of(approve("a2", fixture.pending(2, "A")), approve("a3", fixture.pending(3, "A")),
                    approve("b3", fixture.pending(3, "B")), approve("b2", fixture.pending(2, "B")));
            var result = queued(fixture, configuration, work, null, null, new AtomicBoolean());
            require(result.work.get(0).lastAttempt().batch().batch().size() == 2
                            && result.work.get(2).lastAttempt().batch().batch().size() == 2,
                    "Expected two groups each locking two students");
            String rejection = credit ? "CREDIT_LIMIT_EXCEEDED" : "TIME_CONFLICT";
            require(result.work.stream().filter(r -> rejection.equals(r.reason())).count() == 2,
                    "Expected the two cross-course " + rejection + " rejections");
            report(csv, configuration, scenario, result, 2, true);
        }
    }

    private static void sameRow(Csv csv, Configuration configuration, String scenario) throws Exception {
        try (var fixture = simple(scenario, 10)) {
            var start = apply("a", 2, "C");
            var end = apply("b", 2, "C");
            if (!scenario.equals("duplicate_apply")) {
                var target = fixture.pending(2, "C");
                start = approve("a", target);
                end = request("b", scenario.equals("approve_reject") ? REJECT : APPROVE, target);
            }
            var result = queued(fixture, configuration, List.of(start, end), null, null, new AtomicBoolean());
            checkSameBatch(result, 2);
            String reason = scenario.equals("duplicate_apply") ? "DUPLICATE_APPLICATION" : "INVALID_STATE";
            require(result.work.getFirst().committed() && reason.equals(result.work.getLast().reason())
                    && result.work.getLast().lastAttempt().sqlState() == null, "Unexpected same-row rejection " + scenario);
            report(csv, configuration, scenario, result, 1, true);
        }
    }

    private static void mixed(Csv csv, Configuration configuration) throws Exception {
        try (var fixture = simple("mixed", 10)) {
            fixture.confirmed(5, "C");
            var dropped = target(fixture, 5, "C");
            var result = queued(fixture, configuration, List.of(apply("apply", 2, "C"),
                    approve("approve", fixture.pending(3, "C")),
                    request("reject", REJECT, fixture.pending(4, "C")), request("drop", DROP, dropped)),
                    null, null, new AtomicBoolean());
            report(csv, configuration, "apply_approve_reject_drop", result, 4, true);
        }
    }

    private static void dropBeforeApproval(Csv csv, Configuration configuration) throws Exception {
        try (var fixture = simple("drop_first", 1)) {
            fixture.confirmed(2, "C");
            var result = queued(fixture, configuration, List.of(request("drop", DROP, target(fixture, 2, "C")),
                    approve("approve", fixture.pending(3, "C"))), null, null, new AtomicBoolean());
            checkSameBatch(result, 2);
            report(csv, configuration, "drop_then_approve", result, 2, true);
        }
    }

    private static void continuedWindow(Csv csv, Configuration configuration) throws Exception {
        try (var fixture = simple("window", 10)) {
            var result = queued(fixture, configuration, List.of(approve("a", fixture.pending(2, "C")),
                        approve("b", fixture.pending(3, "C"))),
                    (db, stage, key, position) -> {
                        if (stage == Stage.CHECK && position == 2) LabDatabase.execute(db, """
                                SELECT pg_sleep((greatest(0, extract(epoch FROM end_at - clock_timestamp())) + 0.03)::double precision)
                                FROM registration_periods
                                """);
                    }, unused -> LabDatabase.execute(fixture.connection(),
                            "UPDATE registration_periods SET end_at = clock_timestamp() + interval '1 second'"),
                    new AtomicBoolean());
            checkSameBatch(result, 2);
            var first = result.work.getFirst().lastAttempt();
            var second = result.work.getLast().lastAttempt();
            require(first.window().checked().isBefore(first.window().end())
                    && !second.window().checked().isBefore(second.window().end())
                    && "WINDOW_CLOSED".equals(result.work.getLast().reason()), "Window evidence did not cross the cutoff");
            report(csv, configuration, "window_closes_between_requests", result, 1, true);
        }
    }

    private static void fault(Csv csv, Configuration configuration, String scenario, String sqlState) throws Exception {
        try (var fixture = simple(scenario, 10)) {
            var first = fixture.pending(2, "C");
            var second = fixture.pending(3, "C");
            boolean mid = scenario.equals("mid_batch_sql");
            boolean uncertain = scenario.equals("lost_commit_acknowledgement");
            var loseAck = new AtomicBoolean();
            if (!mid && !uncertain) LabDatabase.execute(fixture.connection(), """
                    CREATE TABLE batch_guard (id bigint REFERENCES users(user_id) DEFERRABLE INITIALLY DEFERRED)
                    """);
            var result = queued(fixture, configuration, List.of(approve("a", first), approve("b", second)),
                    (db, stage, key, position) -> {
                        if (mid && stage == Stage.CHECK && position == 2 || !mid && stage == Stage.COMMIT) {
                            var before = LabDatabase.list(db, "SELECT status FROM course_applications WHERE application_id = ?",
                                    row -> row.getString(1), first.applicationId()).getFirst();
                            if (!before.equals("Confirmed")) throw new AssertionError("First staged write was not visible");
                            if (mid) LabDatabase.execute(db, "SELECT 1 / 0");
                            else if (uncertain) loseAck.set(true);
                            else LabDatabase.execute(db, "INSERT INTO batch_guard VALUES (-1)");
                        }
                    }, null, loseAck);
            checkSameBatch(result, 2);
            var state = uncertain ? PhysicalOutcome.UNKNOWN_COMMIT_OUTCOME : PhysicalOutcome.ROLLED_BACK;
            for (var row : result.work) {
                require(row.lastAttempt().batch().batch().outcome() == state
                        && sqlState.equals(row.lastAttempt().sqlState()) && row.lastAttempt().after() == null,
                        "Incorrect failure evidence in " + scenario);
            }
            require(result.finalRows.get(first.applicationId()).status() == (uncertain ? Status.Confirmed : Status.Pending)
                    && result.finalRows.get(second.applicationId()).status() == (uncertain ? Status.Confirmed : Status.Pending),
                    "Unexpected persisted rows for " + scenario);
            if (uncertain) require(result.history.issues().stream().anyMatch(i -> i.contains("unresolved physical outcome")),
                    "History verifier did not flag unknown commit");
            report(csv, configuration, scenario, result, 0, !uncertain);
        }
    }

    private static void fairness(Csv csv, Configuration configuration) throws Exception {
        try (var fixture = simple("fairness", 10)) {
            course(fixture, "OTHER", 2, 10, 3);
            var other = approve("other", fixture.pending(4, "OTHER"));
            var result = queued(fixture, configuration, List.of(approve("hot-a", fixture.pending(2, "C")),
                    approve("hot-b", fixture.pending(3, "C"))), null, null, new AtomicBoolean(), other);
            checkSameBatch(result, 2);
            report(csv, configuration, "ready_lane_pool_release", result, 2, true);
        }
    }

    private static List<String> sizeOne(Strategy strategy, BatchPolicy policy) throws Exception {
        try (var fixture = simple("size_one", 10);
             var pool = OltpDatabase.pool(fixture.schema(), 2);
             var tx = JdbcTransactions.experiment(pool, fixture.schema(), strategy, SINGLE, 8, null, policy, null)) {
            var initial = snapshot(fixture);
            var ops = new OltpOperations(tx, Fixture.ADMIN);
            var apply = ops.execute(apply("create", 2, "C"));
            var duplicate = ops.execute(apply("dup", 2, "C"));
            var decision = ops.execute(new OltpOperations.Request("decision", APPROVE, 2, "C", apply.applicationId()));
            var history = HistoryVerifier.verify(initial, snapshot(fixture), List.of(apply.history(), duplicate.history(), decision.history()));
            require(history.isPassed() && InvariantChecker.check(fixture.connection(), fixture.schema()).isPassed(),
                    "Invalid singleton history");
            if (strategy.batched()) {
                require(duplicate.lastAttempt().batch().batch().outcome() == PhysicalOutcome.ROLLED_BACK,
                        "Singleton business rejection must roll back");
            }
            return List.of(apply.outcome(), duplicate.reason(), decision.outcome());
        }
    }

    private static Evidence queued(Fixture fixture, Configuration configuration, List<OltpOperations.Request> requests,
                                   BatchProbe fault, BeforeRelease before, AtomicBoolean loseAck,
                                   OltpOperations.Request... independent) throws Exception {
        var blockerKeys = new LinkedHashMap<String, Long>();
        for (var request : requests) {
            blockerKeys.computeIfAbsent(request.course(), ignored -> 8L + blockerKeys.size());
        }
        for (var p : blockerKeys.entrySet()) fixture.pending(p.getValue(), p.getKey());
        var initial = snapshot(fixture);
        var held = new CountDownLatch(blockerKeys.size());
        var release = new CountDownLatch(1);
        var queued = new ArrayList<Future<OltpOperations.Result>>();
        var blockers = new ArrayList<Future<OltpOperations.Result>>();
        var results = new ArrayList<OltpOperations.Result>();
        var extra = new ArrayList<OltpOperations.Result>();
        BatchProbe probe = (db, stage, key, pos) -> {
            if (stage == Stage.CHECK && java.util.Objects.equals(blockerKeys.get(key.course()), key.student())) {
                held.countDown();
                waitFor(release);
            } else if (fault != null && blockerKeys.containsKey(key.course())) {
                if (stage == Stage.COMMIT) require(queued.stream().noneMatch(Future::isDone), "Result published before COMMIT");
                fault.at(db, stage, key, pos);
            }
        };
        try (var pool = OltpDatabase.pool(fixture.schema(), blockerKeys.size() + 1);
             var tx = JdbcTransactions.experiment(ackFault(pool, loseAck), fixture.schema(), configuration.strategy,
                     SINGLE, 24, null, configuration.policy.get(), probe);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var operations = new OltpOperations(tx, Fixture.ADMIN);
            try {
                blockerKeys.forEach((course, student) -> blockers.add(
                        executor.submit(() -> operations.execute(apply("block-" + course, student, course)))));
                waitFor(held);
                var depth = new LinkedHashMap<String, Integer>();
                for (var request : requests) {
                    queued.add(executor.submit(() -> operations.execute(request)));
                    int expected = depth.merge(request.course(), 1, Integer::sum);
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (tx.waiting(request.course()) < expected && System.nanoTime() < deadline) Thread.sleep(1);
                    require(tx.waiting(request.course()) == expected, "Controlled queue did not reach expected depth");
                }
                require(pool.getHikariPoolMXBean().getActiveConnections() == blockerKeys.size(),
                        "Waiting jobs retained routing connections");
                if (before != null) before.run(operations);
                for (var request : independent) {
                    var cold = operations.execute(request);
                    require(cold.committed(), "Ready cold course did not finish while hot course was held");
                    extra.add(cold);
                }
            } finally {
                release.countDown();
            }
            for (var future : queued) results.add(future.get(10, TimeUnit.SECONDS));
            for (var future : blockers) require("DUPLICATE_APPLICATION".equals(future.get(10, TimeUnit.SECONDS).reason()),
                    "Queue blocker unexpectedly changed state");
        }
        var finalRows = snapshot(fixture);
        var history = new ArrayList<>(results);
        history.addAll(extra);
        for (var future : blockers) history.add(future.get());
        return new Evidence(results, HistoryVerifier.verify(initial, finalRows,
                history.stream().map(OltpOperations.Result::history).toList()), checkedRows(fixture, finalRows));
    }

    private static DataSource ackFault(DataSource pool, AtomicBoolean loseAck) {
        return (DataSource) Proxy.newProxyInstance(OltpBatchCorrectness.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (obj, method, args) -> {
                    Object value = invoke(pool, method, args);
                    if (!(value instanceof Connection db)) return value;
                    return Proxy.newProxyInstance(OltpBatchCorrectness.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (connection, call, arguments) -> {
                                Object result = invoke(db, call, arguments);
                                if (call.getName().equals("commit") && loseAck.compareAndSet(true, false)) {
                                    throw new SQLException("Commit acknowledgement lost in test transport", "08006");
                                }
                                return result;
                            });
                });
    }

    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static void report(Csv csv, Configuration cfg, String scenario, Evidence value, long successes,
                               boolean verifiable) throws Exception {
        var history = value.history;
        require(value.work.stream().filter(OltpOperations.Result::committed).count() == successes,
                scenario + " unexpected success count");
        require(history.isPassed() == verifiable, scenario + " history " + history.issues());
        var physical = value.work.stream().map(r -> r.lastAttempt().batch().batch()).distinct().toList();
        csv.row(cfg.strategy, scenario, "PASS", cfg.profile, successes, physical.stream().map(r -> Long.toString(r.id())).toList(),
                physical.stream().map(r -> r.outcome().name()).toList(),
                physical.stream().map(r -> r.sqlState() == null ? "" : r.sqlState()).toList(),
                history.conservation(), history.effects(), history.i5History(), history.i6History());
        csv.flush();
    }

    private static void checkSameBatch(Evidence value, int size) {
        long id = value.work.getFirst().lastAttempt().batch().batch().id();
        for (int i = 0; i < size; i++) {
            var membership = value.work.get(i).lastAttempt().batch();
            require(membership.batch().id() == id && membership.position() == i + 1
                    && membership.batch().size() == size, "Expected same physical transaction and FIFO positions");
        }
    }

    private static Map<Long, HistoryVerifier.ApplicationRow> snapshot(Fixture fixture) throws SQLException {
        return HistoryVerifier.snapshot(fixture.connection(), fixture.schema());
    }

    private static Map<Long, HistoryVerifier.ApplicationRow> checkedRows(Fixture fixture,
            Map<Long, HistoryVerifier.ApplicationRow> rows) throws SQLException {
        var report = InvariantChecker.check(fixture.connection(), fixture.schema());
        require(report.isPassed(), "Snapshot violations " + report.checks());
        return rows;
    }

    private static Fixture simple(String purpose, int capacity) throws SQLException {
        var fixture = Fixture.forPhase7(purpose);
        try {
            fixture.usersAndWindow(12);
            course(fixture, "C", 1, capacity, 3);
            return fixture;
        } catch (SQLException failure) {
            fixture.close();
            throw failure;
        }
    }

    private static void course(Fixture fixture, String name, int day, int capacity, int credits) throws SQLException {
        fixture.course(name, day, "09:00", "10:30", credits, capacity);
    }

    private static Fixture.Target target(Fixture fixture, long student, String course) throws SQLException {
        var row = snapshot(fixture).values().stream().filter(a -> a.studentId() == student && a.courseId().equals(course))
                .findFirst().orElseThrow();
        return new Fixture.Target(row.applicationId(), student, course);
    }

    private static OltpOperations.Request request(String id, OltpOperations.Kind kind, Fixture.Target target) {
        return new OltpOperations.Request(id, kind, target.studentId(), target.courseId(), target.applicationId());
    }

    private static OltpOperations.Request approve(String id, Fixture.Target target) { return request(id, APPROVE, target); }

    private static OltpOperations.Request apply(String id, long student, String course) {
        return new OltpOperations.Request(id, APPLY, student, course, null);
    }

    private static void waitFor(CountDownLatch latch) throws SQLException {
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) throw new SQLException("Test latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("Test interrupted", interrupted);
        }
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalStateException(message);
    }
}
