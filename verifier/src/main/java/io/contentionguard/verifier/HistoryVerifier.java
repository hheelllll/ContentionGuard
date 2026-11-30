package io.contentionguard.verifier;

import io.contentionguard.common.ApiDtos.Status;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

public final class HistoryVerifier {
    public enum Action {
        APPLY(null, Status.Pending, 0),
        APPROVE(Status.Pending, Status.Confirmed, 1),
        REJECT(Status.Pending, Status.Rejected, 1),
        DROP(Status.Confirmed, Status.Dropped, 2),
        LOCK(null, null, 3);

        private final Status from, to;
        private final int order;

        Action(Status from, Status to, int order) {
            this.from = from;
            this.to = to;
            this.order = order;
        }
    }

    public enum Outcome { COMMITTED, BUSINESS_REJECTED, SERIALIZATION_FAILURE, DEADLOCK, ERROR, UNKNOWN_COMMIT_OUTCOME }
    public enum BatchStatus { COMMITTED, ROLLED_BACK, UNKNOWN_COMMIT_OUTCOME, ROLLBACK_UNCONFIRMED, NOT_STARTED }
    public record Batch(long id, int position, int size, BatchStatus status) {}
    public enum Verdict { PASS, FAIL, NOT_VERIFIABLE }

    public record ApplicationRow(long applicationId, long studentId, String courseId, Status status,
                                 Instant createdAt, Instant decidedAt, Long decidedBy) {}

    public record WindowEvidence(int periodId, Instant checkedAt, Instant startAt, Instant endAt, boolean active) {
        public boolean isOpen() {
            return active && !checkedAt.isBefore(startAt) && checkedAt.isBefore(endAt);
        }
    }

    /** Window and before/after rows are supplied only when observed at their stated boundary. */
    public record Operation(String opId, Action action, Long applicationId, long studentId, String courseId,
                            Outcome outcome, String errorOrSqlState, long durationNanos, String stage,
                            WindowEvidence window, ApplicationRow before, ApplicationRow after, Batch batch) {
        public Operation(String opId, Action action, Long applicationId, long studentId, String courseId,
                         Outcome outcome, String errorOrSqlState, long durationNanos, String stage,
                         WindowEvidence window, ApplicationRow before, ApplicationRow after) {
            this(opId, action, applicationId, studentId, courseId, outcome, errorOrSqlState, durationNanos, stage,
                    window, before, after, null);
        }
    }

    public record Counts(long initialConfirmed, long finalConfirmed, long initialPending, long finalPending,
                         long committedApplies, long committedApprovals, long committedRejections, long committedDrops) {}

    public record Report(Verdict conservation, Verdict effects, Verdict i5History, Verdict i6History,
                         Counts counts, List<String> issues) {
        public Report {
            issues = List.copyOf(issues);
        }

        public boolean isPassed() {
            return conservation == Verdict.PASS && effects == Verdict.PASS
                    && i5History != Verdict.FAIL && i6History != Verdict.FAIL;
        }
    }

    static final String COLUMNS = "application_id, student_id, course_id, status, created_at, decided_at, decided_by";

    private record Expected(Status status, ApplicationRow observed, Instant createdAt) {}

    private HistoryVerifier() {}

    public static Map<Long, ApplicationRow> snapshot(Connection db, String schema) throws SQLException {
        return snapshot(db, schema, null);
    }

    public static Map<Long, ApplicationRow> snapshot(Connection db, String schema, String coursePrefix) throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM " + Database.identifier(schema) + ".course_applications";
        var rows = coursePrefix == null ? Database.list(db, sql, HistoryVerifier::row)
                : Database.list(db, sql + " WHERE starts_with(course_id, ?)", HistoryVerifier::row, coursePrefix);
        var snapshot = new HashMap<Long, ApplicationRow>();
        for (var row : rows) snapshot.put(row.applicationId(), row);
        return Map.copyOf(snapshot);
    }

    static ApplicationRow row(ResultSet row) throws SQLException {
        var decided = row.getObject("decided_at", OffsetDateTime.class);
        return new ApplicationRow(row.getLong("application_id"), row.getLong("student_id"), row.getString("course_id"),
                Status.valueOf(row.getString("status")), row.getObject("created_at", OffsetDateTime.class).toInstant(),
                decided == null ? null : decided.toInstant(), row.getObject("decided_by", Long.class));
    }

    public static Report verify(Map<Long, ApplicationRow> initial, Map<Long, ApplicationRow> actual,
                                List<Operation> operations) {
        var commits = operations.stream().filter(op -> op.outcome() == Outcome.COMMITTED && op.action() != Action.LOCK)
                .sorted(Comparator.comparingLong((Operation op) -> op.batch() == null ? 0L : op.batch().id())
                        .thenComparingInt(op -> op.batch() == null ? op.action().order : op.batch().position())).toList();
        var counts = new Counts(count(initial, Status.Confirmed), count(actual, Status.Confirmed),
                count(initial, Status.Pending), count(actual, Status.Pending), commits(commits, Action.APPLY),
                commits(commits, Action.APPROVE), commits(commits, Action.REJECT), commits(commits, Action.DROP));
        boolean conserved = counts.finalConfirmed() == counts.initialConfirmed() + counts.committedApprovals() - counts.committedDrops()
                && counts.finalPending() == counts.initialPending() + counts.committedApplies()
                - counts.committedApprovals() - counts.committedRejections();

        var issues = new ArrayList<String>();
        var effects = new ArrayList<String>();
        checkBatches(operations, effects);
        var transitions = new ArrayList<String>();
        var windows = new ArrayList<String>();
        var opIds = new HashSet<String>();
        int appOperations = 0;
        int observedWindows = 0;
        for (var op : operations) {
            if (!opIds.add(op.opId())) effects.add("duplicate opId " + op.opId());
            if (op.action() == Action.LOCK) continue;
            appOperations++;
            if (op.window() != null) {
                observedWindows++;
                boolean closedRejection = op.outcome() == Outcome.BUSINESS_REJECTED
                        && "WINDOW_CLOSED".equals(op.errorOrSqlState());
                if ((op.outcome() == Outcome.COMMITTED || op.outcome() == Outcome.BUSINESS_REJECTED)
                        && op.window().isOpen() == closedRejection) windows.add(op.opId() + " contradicts its window check");
            }
            if (op.applicationId() != null) {
                var identity = initial.getOrDefault(op.applicationId(), actual.get(op.applicationId()));
                if (identity != null && !matches(op, identity)) effects.add(op.opId() + " target identity differs");
            }
        }
        boolean missingWindow = appOperations == 0 || observedWindows != appOperations;

        var expected = new HashMap<Long, Expected>();
        initial.forEach((key, row) -> expected.put(key, new Expected(row.status(), row, row.createdAt())));
        boolean missingTransition = commits.isEmpty();
        for (var op : commits) {
            if (op.applicationId() == null) {
                transitions.add(op.opId() + " committed without an application ID");
                continue;
            }
            var prior = expected.get(op.applicationId());
            var status = prior == null ? null : prior.status();
            if (op.action().from != status) {
                transitions.add(op.opId() + " illegal " + op.action() + " from " + status);
                continue;
            }
            if (op.before() != null && (op.action() == Action.APPLY || !matches(op, op.before())
                    || op.before().status() != status
                    || (prior.observed() != null && !prior.observed().equals(op.before()))
                    || (prior.createdAt() != null && !prior.createdAt().equals(op.before().createdAt())))) {
                transitions.add(op.opId() + " observed pre-state contradicts its chain");
            }
            var after = op.after();
            missingTransition |= after == null || (op.action() != Action.APPLY && op.before() == null);
            Instant creation = prior == null ? (after == null ? null : after.createdAt()) : prior.createdAt();
            var before = op.before() != null ? op.before() : prior == null ? null : prior.observed();
            if (after != null && (!matches(op, after) || after.status() != op.action().to
                    || (creation != null && !creation.equals(after.createdAt())) || !auditMatches(op.action(), before, after))) {
                transitions.add(op.opId() + " observed post-state contradicts its transition");
            }
            expected.put(op.applicationId(), new Expected(op.action().to, after, creation));
        }

        expected.forEach((key, state) -> {
            var finalRow = actual.get(key);
            var initialRow = initial.get(key);
            if (finalRow == null || finalRow.status() != state.status()
                    || (state.observed() != null && !state.observed().equals(finalRow))
                    || (state.createdAt() != null && !state.createdAt().equals(finalRow.createdAt()))
                    || (initialRow != null && (initialRow.studentId() != finalRow.studentId()
                    || !initialRow.courseId().equals(finalRow.courseId())))) {
                effects.add("unexplained final state for application " + key);
            }
        });
        for (var key : actual.keySet()) {
            if (!expected.containsKey(key)) effects.add("unexplained new application " + key);
        }

        if (!conserved) issues.add("Confirmed or Pending counts violate the committed-operation balance");
        issues.addAll(effects);
        issues.addAll(windows);
        issues.addAll(transitions);
        return new Report(conserved ? Verdict.PASS : Verdict.FAIL,
                effects.isEmpty() && transitions.isEmpty() ? Verdict.PASS : Verdict.FAIL,
                coverage(windows, missingWindow), coverage(transitions, missingTransition), counts, issues);
    }

    private static void checkBatches(List<Operation> operations, List<String> issues) {
        var batches = new HashMap<Long, List<Operation>>();
        for (var op : operations) {
            if (op.batch() != null) batches.computeIfAbsent(op.batch().id(), ignored -> new ArrayList<>()).add(op);
        }
        batches.forEach((id, members) -> {
            var first = members.getFirst();
            var batch = first.batch();
            if (batch.status() == BatchStatus.UNKNOWN_COMMIT_OUTCOME
                    || batch.status() == BatchStatus.ROLLBACK_UNCONFIRMED) {
                issues.add("batch " + id + " has unresolved physical outcome " + batch.status());
            }
            var positions = new HashSet<Integer>();
            for (var op : members) {
                var member = op.batch();
                if (member.size() != batch.size() || member.status() != batch.status()
                        || !op.courseId().equals(first.courseId()) || member.position() < 1
                        || member.position() > batch.size() || !positions.add(member.position())) {
                    issues.add(op.opId() + " has inconsistent batch membership " + id);
                }
                if (op.outcome() == Outcome.COMMITTED && batch.status() != BatchStatus.COMMITTED
                        || op.outcome() != Outcome.COMMITTED && op.after() != null) {
                    issues.add(op.opId() + " reports a transition without a confirmed commit");
                }
            }
            if (members.size() != batch.size()) issues.add("incomplete batch " + id);
        });
    }

    private static boolean auditMatches(Action action, ApplicationRow before, ApplicationRow after) {
        if (action == Action.APPLY) return after.decidedAt() == null && after.decidedBy() == null;
        if (after.decidedAt() == null || after.decidedBy() == null || after.decidedAt().isBefore(after.createdAt())) {
            return false;
        }
        return action != Action.DROP || before == null || (after.decidedAt().equals(before.decidedAt())
                && after.decidedBy().equals(before.decidedBy()));
    }

    private static boolean matches(Operation op, ApplicationRow row) {
        return op.applicationId() == row.applicationId() && op.studentId() == row.studentId()
                && op.courseId().equals(row.courseId());
    }

    private static Verdict coverage(List<String> issues, boolean missing) {
        return !issues.isEmpty() ? Verdict.FAIL : missing ? Verdict.NOT_VERIFIABLE : Verdict.PASS;
    }

    private static long count(Map<Long, ApplicationRow> rows, Status status) {
        return rows.values().stream().filter(row -> row.status() == status).count();
    }

    private static long commits(List<Operation> committed, Action action) {
        return committed.stream().filter(op -> op.action() == action).count();
    }
}
