package io.contentionguard.verifier;

import io.contentionguard.common.ApiDtos.Status;
import io.contentionguard.verifier.Fixture.Target;
import io.contentionguard.verifier.HistoryVerifier.ApplicationRow;
import io.contentionguard.verifier.HistoryVerifier.Operation;
import io.contentionguard.verifier.HistoryVerifier.WindowEvidence;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static io.contentionguard.verifier.Database.*;
import static io.contentionguard.verifier.HistoryVerifier.Action.*;
import static io.contentionguard.verifier.HistoryVerifier.Outcome.*;
import static io.contentionguard.verifier.HistoryVerifier.Verdict.*;

public final class AdversarialSuite {
    public enum Protocol {
        B0("B0", Connection.TRANSACTION_READ_COMMITTED),
        B0_SI("B0-SI", Connection.TRANSACTION_REPEATABLE_READ),
        B1("B1", Connection.TRANSACTION_READ_COMMITTED),
        B3_SSI("B3-SSI", Connection.TRANSACTION_SERIALIZABLE),
        INCONSISTENT("Inconsistent", Connection.TRANSACTION_READ_COMMITTED);

        final String label;
        final int isolation;

        Protocol(String label, int isolation) {
            this.label = label;
            this.isolation = isolation;
        }
    }

    public enum Scenario {
        A1("I1", "COURSE_FULL", 3, 2),
        A2("I2", "TIME_CONFLICT", 2, 1),
        A3("I3", "CREDIT_LIMIT_EXCEEDED", 21, 18),
        A4("", "", 0, 0);

        final String violated;
        final String error;
        final long unprotectedMetric, protectedMetric;

        Scenario(String violated, String error, long unprotectedMetric, long protectedMetric) {
            this.violated = violated;
            this.error = error;
            this.unprotectedMetric = unprotectedMetric;
            this.protectedMetric = protectedMetric;
        }
    }

    public record Run(Scenario scenario, Protocol protocol, int repeat, String schema, List<Operation> operations,
                      long observedValue, InvariantReport snapshot, HistoryVerifier.Report history, boolean matched) {}

    private static final String TIME_CONFLICT = sql("queries/check_time_conflict.sql");
    private static final String CONFIRMED_CREDITS = sql("queries/student_confirmed_credits.sql");
    private static final String APPLICATION = "SELECT " + HistoryVerifier.COLUMNS
            + " FROM course_applications WHERE application_id = ?";

    private record Admission(int capacity, int credits, int limit, WindowEvidence window) {}

    private AdversarialSuite() {}

    public static List<Run> run(int repeats, boolean keepData) throws Exception {
        var results = new ArrayList<Run>();
        for (var scenario : Scenario.values()) {
            var protocols = scenario == Scenario.A4 ? List.of(Protocol.INCONSISTENT, Protocol.B1)
                    : List.of(Protocol.B0, Protocol.B0_SI, Protocol.B1, Protocol.B3_SSI);
            for (var protocol : protocols) {
                for (int repeat = 1; repeat <= repeats; repeat++) results.add(runOne(scenario, protocol, repeat, keepData));
            }
        }
        return List.copyOf(results);
    }

    private static Run runOne(Scenario scenario, Protocol protocol, int repeat, boolean keepData) throws Exception {
        try (var fixture = new Fixture(scenario.name().toLowerCase(Locale.ROOT), keepData)) {
            var targets = seed(fixture, scenario);
            var initial = HistoryVerifier.snapshot(fixture.connection, fixture.schema);
            if (!InvariantChecker.check(fixture.connection, fixture.schema).isPassed()) {
                throw new IllegalStateException("Invalid initial fixture " + fixture.schema);
            }
            // The B1 path only uses the common start latch in Burst.
            var barrier = protocol == Protocol.B1 ? null : new CyclicBarrier(2);
            List<Callable<Operation>> workers = List.of(
                    () -> transaction(fixture, protocol, scenario, targets.get(0), "T1", barrier),
                    () -> transaction(fixture, protocol, scenario, targets.get(1), "T2", barrier));
            var operations = Burst.run(workers);
            var history = HistoryVerifier.verify(initial, HistoryVerifier.snapshot(fixture.connection, fixture.schema), operations);
            var snapshot = InvariantChecker.check(fixture.connection, fixture.schema);
            long metric = metric(fixture.connection, scenario);
            boolean matched = matches(scenario, protocol, operations, metric, snapshot, history);
            return new Run(scenario, protocol, repeat, fixture.schema, operations, metric, snapshot, history, matched);
        }
    }

    public static List<Target> seed(Fixture fixture, Scenario scenario) throws SQLException {
        fixture.usersAndWindow(4);
        return switch (scenario) {
            case A1 -> {
                fixture.course("C_CAP", 1, "09:00", "10:30", 3, 2);
                fixture.confirmed(4, "C_CAP");
                yield List.of(fixture.pending(2, "C_CAP"), fixture.pending(3, "C_CAP"));
            }
            case A2 -> {
                fixture.course("C_MON1", 1, "09:00", "10:30", 3, 20);
                fixture.course("C_MON2", 1, "10:00", "11:30", 3, 20);
                yield List.of(fixture.pending(2, "C_MON1"), fixture.pending(2, "C_MON2"));
            }
            case A3 -> {
                fixture.fifteenCredits(2);
                fixture.course("C_CREDIT1", 2, "09:00", "10:00", 3, 20);
                fixture.course("C_CREDIT2", 3, "09:00", "10:00", 3, 20);
                yield List.of(fixture.pending(2, "C_CREDIT1"), fixture.pending(2, "C_CREDIT2"));
            }
            case A4 -> {
                fixture.course("C1", 1, "09:00", "10:00", 3, 20);
                var target = fixture.pending(2, "C1");
                yield List.of(target, target);
            }
        };
    }

    private static Operation transaction(Fixture fixture, Protocol protocol, Scenario scenario, Target target,
                                         String opId, CyclicBarrier barrier) throws Exception {
        long started = System.nanoTime();
        var action = scenario == Scenario.A4 ? LOCK : APPROVE;
        WindowEvidence window = null;
        ApplicationRow before = null;
        String stage = "SETUP";
        try (var db = fixture.worker()) {
            db.setTransactionIsolation(protocol.isolation);
            db.setAutoCommit(false);
            try {
                execute(db, "SET LOCAL statement_timeout = '8s'");
                if (protocol == Protocol.B1 || scenario == Scenario.A4) {
                    boolean reverse = protocol == Protocol.INCONSISTENT && opId.equals("T2");
                    stage = reverse ? "LOCK_STUDENT" : "LOCK_COURSE";
                    lock(db, target, reverse);
                    if (protocol == Protocol.INCONSISTENT) barrier.await(5, TimeUnit.SECONDS);
                    stage = reverse ? "LOCK_COURSE" : "LOCK_STUDENT";
                    lock(db, target, !reverse);
                }
                ApplicationRow after = null;
                if (scenario != Scenario.A4) {
                    stage = "CHECK";
                    before = one(db, APPLICATION, HistoryVerifier::row, target.applicationId());
                    if (before.status() != Status.Pending || before.studentId() != target.studentId()
                            || !before.courseId().equals(target.courseId())) {
                        throw new IllegalStateException("Approval fixture does not match the requested Pending row");
                    }
                    var admission = admission(db, target);
                    window = admission.window();
                    String rejected = check(db, target, admission);
                    if (!rejected.isEmpty()) {
                        db.rollback();
                        return new Operation(opId, action, target.applicationId(), target.studentId(), target.courseId(),
                                BUSINESS_REJECTED, rejected, System.nanoTime() - started, stage, window, before, null);
                    }
                    if (barrier != null) barrier.await(5, TimeUnit.SECONDS);
                    stage = "UPDATE";
                    var changed = list(db, """
                            UPDATE course_applications SET status = 'Confirmed', decided_at = clock_timestamp(), decided_by = ?
                            WHERE application_id = ? AND status = 'Pending'
                            RETURNING
                            """ + HistoryVerifier.COLUMNS, HistoryVerifier::row, Fixture.ADMIN, target.applicationId());
                    if (changed.size() != 1) {
                        throw new IllegalStateException("Conditional approval updated an unexpected number of rows");
                    }
                    after = changed.getFirst();
                }
                stage = "COMMIT";
                db.commit();
                return new Operation(opId, action, target.applicationId(), target.studentId(), target.courseId(),
                        COMMITTED, "", System.nanoTime() - started, stage, window, before, after);
            } catch (SQLException failure) {
                db.rollback();
                String state = failure.getSQLState();
                var outcome = switch (state) {
                    case "40001" -> SERIALIZATION_FAILURE;
                    case "40P01" -> DEADLOCK;
                    case null, default -> ERROR;
                };
                return new Operation(opId, action, target.applicationId(), target.studentId(), target.courseId(),
                        outcome, state, System.nanoTime() - started, stage, window, before, null);
            }
        }
    }

    private static void lock(Connection db, Target target, boolean student) throws SQLException {
        if (student) {
            one(db, "SELECT user_id FROM users WHERE user_id = ? FOR UPDATE", row -> row.getLong(1), target.studentId());
        } else {
            one(db, "SELECT course_id FROM courses WHERE course_id = ? FOR UPDATE", row -> row.getString(1), target.courseId());
        }
    }

    private static Admission admission(Connection db, Target target) throws SQLException {
        return one(db, """
                SELECT c.capacity, c.credits, u.max_credits, p.period_id, t.at, p.start_at, p.end_at, p.is_active
                FROM courses AS c JOIN registration_periods AS p USING (period_id)
                JOIN users AS u ON u.user_id = ? CROSS JOIN (SELECT clock_timestamp() AS at) AS t
                WHERE c.course_id = ?
                """, r -> new Admission(r.getInt(1), r.getInt(2), r.getInt(3), new WindowEvidence(r.getInt(4),
                r.getObject(5, OffsetDateTime.class).toInstant(), r.getObject(6, OffsetDateTime.class).toInstant(),
                r.getObject(7, OffsetDateTime.class).toInstant(), r.getBoolean(8))), target.studentId(), target.courseId());
    }

    private static String check(Connection db, Target target, Admission admission) throws SQLException {
        if (!admission.window().isOpen()) return "WINDOW_CLOSED";
        if (confirmed(db, target.courseId()) >= admission.capacity()) return "COURSE_FULL";
        if (one(db, TIME_CONFLICT, row -> row.getBoolean(1), target.studentId(), target.courseId())) return "TIME_CONFLICT";
        if (credits(db, target.studentId(), admission.window().periodId()) + admission.credits() > admission.limit()) {
            return "CREDIT_LIMIT_EXCEEDED";
        }
        return "";
    }

    static long confirmed(Connection db, String course) throws SQLException {
        return one(db, "SELECT count(*) FROM course_applications WHERE course_id = ? AND status = 'Confirmed'",
                row -> row.getLong(1), course);
    }

    static long credits(Connection db, long student, int period) throws SQLException {
        return one(db, CONFIRMED_CREDITS, row -> row.getLong(1), student, period);
    }

    private static long metric(Connection db, Scenario scenario) throws SQLException {
        return switch (scenario) {
            case A1 -> confirmed(db, "C_CAP");
            case A2 -> confirmed(db, "C_MON1") + confirmed(db, "C_MON2");
            case A3 -> credits(db, 2, 1);
            case A4 -> confirmed(db, "C1");
        };
    }

    private static boolean matches(Scenario scenario, Protocol protocol, List<Operation> ops, long metric,
                                   InvariantReport snapshot, HistoryVerifier.Report history) {
        if (!history.isPassed()) return false;
        long committed = ops.stream().filter(op -> op.outcome() == COMMITTED).count();
        if (scenario == Scenario.A4) {
            return snapshot.isPassed() && metric == 0 && (protocol == Protocol.B1 ? committed == 2
                    : committed == 1 && ops.stream().anyMatch(op -> op.outcome() == DEADLOCK
                    && "40P01".equals(op.errorOrSqlState())));
        }
        if (history.i5History() != PASS || history.i6History() != PASS) return false;
        if (protocol == Protocol.B0 || protocol == Protocol.B0_SI) {
            return committed == 2 && metric == scenario.unprotectedMetric && snapshot.getTotalViolations() == 1
                    && snapshot.checks().stream().anyMatch(c -> c.invariant().equals(scenario.violated) && c.violations() == 1);
        }
        if (committed != 1 || metric != scenario.protectedMetric || !snapshot.isPassed()) return false;
        return ops.stream().anyMatch(op -> protocol == Protocol.B1
                ? op.outcome() == BUSINESS_REJECTED && scenario.error.equals(op.errorOrSqlState())
                : op.outcome() == SERIALIZATION_FAILURE && "40001".equals(op.errorOrSqlState())
                    && (op.stage().equals("UPDATE") || op.stage().equals("COMMIT")));
    }
}
