package io.contentionguard.server.transaction;

import io.contentionguard.common.ApiDtos.Application;
import io.contentionguard.common.ApiDtos.CreatedApplication;
import io.contentionguard.server.exception.ApiFailure;
import io.contentionguard.server.repository.ApplicationRepository;
import io.contentionguard.server.repository.CourseRepository;
import io.contentionguard.server.repository.ResourceVersions;
import io.contentionguard.server.repository.UserRepository;
import org.postgresql.util.PSQLException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

public final class JdbcTransactions implements AutoCloseable {
    public enum Strategy {
        B1, B2, B3, B4, P1_FIXED, P1_ADAPTIVE;

        public static final List<Strategy> BASELINES = List.of(B1, B2, B3, B4);

        public boolean batched() { return this == P1_FIXED || this == P1_ADAPTIVE; }
        public String toString() {
            return switch (this) {
                case P1_FIXED -> "P1-Fixed";
                case P1_ADAPTIVE -> "P1-Adaptive";
                default -> name();
            };
        }
        public static Strategy parse(String text) {
            return Strategy.valueOf(text.toUpperCase(java.util.Locale.ROOT).replace('-', '_'));
        }
    }
    public enum Stage { CONNECTION, TARGET, LOCK_COURSE, LOCK_STUDENT, VERSIONS, CHECK, RECHECK,
        CAS_COURSE, CAS_STUDENT, UPDATE, READ_BACK, COMMIT, READ }

    public record Resources(String course, long student) {}

    public record Retry(int attempts, long baseNanos, long maxNanos) {
        public Retry {
            if (attempts < 1 || baseNanos < 0 || maxNanos < baseNanos || maxNanos >= Long.MAX_VALUE) {
                throw new IllegalArgumentException("Invalid retry policy");
            }
        }

        long delay(int failedAttempt) {
            long upper = baseNanos;
            for (int i = 1; i < failedAttempt && upper < maxNanos; i++) {
                upper = upper > maxNanos / 2 ? maxNanos : upper * 2;
            }
            return ThreadLocalRandom.current().nextLong(upper / 2, upper + 1);
        }
    }

    public static final class Exhausted extends SQLException {
        private final String reason;
        Exhausted(String reason, SQLException last) {
            super("RETRY_EXHAUSTED", last.getSQLState(), last);
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    private static final class VersionConflict extends SQLException {
        VersionConflict() { super("OCC_VERSION_CONFLICT"); }
    }

    @FunctionalInterface
    public interface Work<T> { T execute(Connection connection) throws SQLException; }

    @FunctionalInterface
    public interface Call<T> { T execute() throws SQLException; }

    @FunctionalInterface
    public interface Selection<T> {
        Work<T> validate(Connection db, Resources resources, Attempt attempt) throws SQLException;
    }

    @FunctionalInterface
    public interface Probe {
        void at(Stage stage, Resources resources, int attempt) throws SQLException;
    }

    public enum PhysicalOutcome { COMMITTED, ROLLED_BACK, UNKNOWN_COMMIT_OUTCOME, ROLLBACK_UNCONFIRMED, NOT_STARTED }

    public record BatchData(long id, String course, int size, int depth, long pickedNanos, long oldestWaitNanos,
                            BatchPolicy.Decision policy, PhysicalOutcome outcome, Stage failureStage, String sqlState,
                            boolean failed, long executionNanos) {}
    public record BatchMember(BatchData batch, int position) {}

    public static final class BatchFailure extends SQLException {
        final PhysicalOutcome outcome;
        BatchFailure(PhysicalOutcome outcome, Exception cause) {
            super(outcome == PhysicalOutcome.UNKNOWN_COMMIT_OUTCOME ? outcome.name() : "BATCH_FAILED",
                    cause instanceof SQLException sql ? sql.getSQLState() : null, cause);
            this.outcome = outcome;
        }
        public PhysicalOutcome outcome() { return outcome; }
    }

    @FunctionalInterface
    public interface BatchProbe {
        void at(Connection db, Stage stage, Resources resources, int position) throws SQLException;
    }

    public record AttemptData(int number, Stage stage, boolean physical, boolean committed, String reason, String sqlState,
                              long connectionNanos, long databaseNanos, long lockNanos, long backoffNanos,
                              Resources resources, CourseRepository.Window window, ApplicationRepository.State before,
                              ApplicationRepository.State after, int courseLocks, int studentLocks,
                              int connectionAcquisitions, BatchMember batch) {}

    public record Observation<T>(T value, Exception failure, List<AttemptData> attempts, long durationNanos,
                                 long routingNanos, long routingConnectionNanos, long queueNanos, int queueDepth) {}

    public static final class Attempt {
        private final int number;
        private final boolean observed;
        private Stage stage = Stage.CONNECTION;
        private boolean physical, committed;
        private String reason = "", sqlState;
        private long connectionNanos, databaseNanos, lockNanos, backoffNanos;
        private Resources resources;
        private CourseRepository.Window window;
        private int courseLocks, studentLocks, connectionAcquisitions;
        private BatchMember batch;
        private ApplicationRepository.State before, after;

        Attempt(int number, boolean observed) {
            this.number = number;
            this.observed = observed;
        }

        public void window(CourseRepository.Window value) { if (observed) window = value; }
        public void before(ApplicationRepository.State value) { if (observed) before = value; }
        public void after(Application value) { if (observed) after = ApplicationRepository.State.from(value); }
        public void after(CreatedApplication value) {
            if (observed) after = ApplicationRepository.State.from(value, resources.student(), resources.course());
        }
        public void updating() { stage = Stage.UPDATE; }
        public void readingResult() { stage = Stage.READ_BACK; }

        private AttemptData data() {
            return new AttemptData(number, stage, physical, committed, reason, sqlState, connectionNanos,
                    databaseNanos, lockNanos, backoffNanos, resources, window, before, committed ? after : null,
                    courseLocks, studentLocks, connectionAcquisitions, batch);
        }
    }

    private static final class Trace {
        final List<Attempt> attempts = new ArrayList<>();
        long routing, routingConnection, queue;
        int depth;
    }

    static final class BatchCall<T> {
        final Resources resources;
        final Work<Resources> target;
        final Selection<T> action;
        final Trace trace;
        final long enqueued = System.nanoTime();
        final CompletableFuture<T> result = new CompletableFuture<>();
        final Attempt attempt;
        T value;
        ApiFailure rejection;

        BatchCall(Resources resources, Work<Resources> target, Selection<T> action, Trace trace) {
            this.resources = resources;
            this.target = target;
            this.action = action;
            this.trace = trace;
            attempt = new Attempt(1, trace != null);
            attempt.resources = resources;
        }

        void execute(Connection db, int position, BatchProbe probe) throws SQLException {
            Work<T> mutation;
            try {
                attempt.stage = Stage.TARGET;
                if (!resources.equals(target.execute(db))) {
                    throw new SQLException("Queued request resource changed", "55000");
                }
                attempt.stage = Stage.CHECK;
                if (probe != null) probe.at(db, Stage.CHECK, resources, position);
                mutation = action.validate(db, resources, attempt);
            } catch (ApiFailure rejected) {
                rejection = rejected;
                return;
            }
            value = mutation.execute(db);
        }

        void publish(Exception failure) {
            if (failure != null) result.completeExceptionally(failure);
            else if (rejection != null) result.completeExceptionally(rejection);
            else result.complete(value);
        }
    }

    private final DataSource source;
    private final Strategy strategy;
    private final Retry retry;
    private final CourseQueue queue;
    private final Probe probe;
    private final BatchProbe batchProbe;
    private final boolean experimental;
    private final ThreadLocal<Trace> trace = new ThreadLocal<>();

    public JdbcTransactions(DataSource source) {
        this(source, Strategy.B1, new Retry(1, 0, 0), 0, null, null, null, false);
    }

    private JdbcTransactions(DataSource source, Strategy strategy, Retry retry, int queueCapacity, Probe probe,
                             BatchPolicy policy, BatchProbe batchProbe, boolean experimental) {
        this.source = source;
        this.strategy = strategy;
        this.retry = retry;
        this.queue = strategy.batched() ? new CourseQueue(queueCapacity, policy, this::batch)
                : strategy == Strategy.B4 ? new CourseQueue(queueCapacity) : null;
        this.probe = probe;
        this.batchProbe = batchProbe;
        this.experimental = experimental;
    }

    public static JdbcTransactions experiment(DataSource source, String schema, Strategy strategy, Retry retry,
                                              int queueCapacity, Probe probe) throws SQLException {
        return experiment(source, schema, strategy, retry, queueCapacity, probe, null, null);
    }

    public static JdbcTransactions experiment(DataSource source, String schema, Strategy strategy, Retry retry,
                                              int queueCapacity, Probe probe, BatchPolicy policy, BatchProbe batchProbe)
            throws SQLException {
        if (strategy.batched() && (policy == null || !schema.startsWith("cg_phase7_"))) {
            throw new IllegalArgumentException("P1 requires a policy and an isolated Phase 7 schema");
        }
        if (!schema.matches("cg_phase[67]_[a-z0-9_]+")) {
            throw new IllegalArgumentException("An isolated Phase 6 or 7 schema is required");
        }
        try (var db = source.getConnection()) {
            if (!schema.equals(db.getSchema())) throw new IllegalArgumentException("Pool schema does not match " + schema);
        }
        return new JdbcTransactions(source, strategy, retry, queueCapacity, probe, policy, batchProbe, true);
    }

    public <T> Observation<T> observe(Call<T> call) {
        var evidence = new Trace();
        trace.set(evidence);
        T value = null;
        Exception failure = null;
        long start = System.nanoTime();
        try {
            value = call.execute();
        } catch (Exception error) {
            failure = error;
        } finally {
            trace.remove();
        }
        long duration = System.nanoTime() - start;
        return new Observation<>(value, failure, evidence.attempts.stream().map(Attempt::data).toList(), duration,
                evidence.routing, evidence.routingConnection, evidence.queue, evidence.depth);
    }

    public <T> T read(Work<T> work) throws SQLException {
        var observation = trace.get();
        if (observation == null) {
            try (var db = source.getConnection()) { return work.execute(db); }
        }
        var attempt = new Attempt(1, true);
        observation.attempts.add(attempt);
        long started = System.nanoTime();
        try (var db = source.getConnection()) {
            attempt.connectionNanos = System.nanoTime() - started;
            attempt.connectionAcquisitions = 1;
            attempt.physical = true;
            attempt.stage = Stage.READ;
            long execution = System.nanoTime();
            try {
                T value = work.execute(db);
                attempt.committed = true;
                attempt.reason = "READ_OK";
                return value;
            } finally {
                attempt.databaseNanos = System.nanoTime() - execution;
            }
        } catch (SQLException | RuntimeException failure) {
            failure(attempt, failure);
            if (!attempt.physical) attempt.connectionNanos = System.nanoTime() - started;
            throw failure;
        }
    }

    public <T> T write(Work<T> work) throws SQLException {
        if (experimental) throw new IllegalStateException("Experimental schemas use enrollment mutations only");
        return transaction(Connection.TRANSACTION_READ_COMMITTED, new Attempt(1, false), work);
    }

    public <T> T select(Resources known, Work<Resources> target, Selection<T> action) throws SQLException {
        var evidence = trace.get();
        if (queue == null) return selected(target, action, evidence);
        Resources routed = known == null ? route(target, evidence) : known;
        if (strategy.batched()) {
            var accepted = queue.submit(new BatchCall<>(routed, target, action, evidence));
            if (evidence != null) evidence.depth = accepted.depth();
            return CourseQueue.await(accepted);
        }
        String course = routed.course();
        long enqueued = System.nanoTime();
        var accepted = queue.submit(course, () -> {
            if (evidence != null) evidence.queue = System.nanoTime() - enqueued;
            return selected(target, action, evidence);
        });
        if (evidence != null) evidence.depth = accepted.depth();
        return CourseQueue.await(accepted);
    }

    private Resources route(Work<Resources> target, Trace evidence) throws SQLException {
        long start = System.nanoTime();
        try (var db = source.getConnection()) {
            if (evidence != null) evidence.routingConnection = System.nanoTime() - start;
            return target.execute(db);
        } finally {
            if (evidence != null) evidence.routing = System.nanoTime() - start;
        }
    }

    private void batch(CourseQueue.Group group) {
        var calls = group.calls();
        var head = calls.getFirst().attempt;
        long began = System.nanoTime();
        for (var call : calls) {
            if (call.trace != null) {
                call.trace.queue = began - call.enqueued;
                call.trace.attempts.add(call.attempt);
            }
        }

        var active = head;
        var outcome = PhysicalOutcome.NOT_STARTED;
        Stage failureStage = null;
        Exception error = null;
        try (var db = source.getConnection()) {
            head.connectionNanos = System.nanoTime() - began;
            head.connectionAcquisitions = 1;
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            db.setAutoCommit(false);
            head.physical = true;
            long transactionStart = System.nanoTime();
            boolean commitSent = false;
            try {
                var locked = lockBatch(db, group, head);
                boolean succeeded = false;
                for (int i = 0; i < calls.size(); i++) {
                    var call = calls.get(i);
                    active = call.attempt;
                    if (locked.contains(call.resources.student())) {
                        call.execute(db, i + 1, batchProbe);
                        succeeded |= call.rejection == null;
                    } else {
                        call.rejection = new ApiFailure(ApiFailure.Code.NOT_FOUND);
                    }
                }
                if (succeeded) {
                    active.stage = Stage.COMMIT;
                    if (batchProbe != null) batchProbe.at(db, Stage.COMMIT, head.resources, calls.size());
                    commitSent = true;
                    db.commit();
                    outcome = PhysicalOutcome.COMMITTED;
                } else {
                    db.rollback();
                    outcome = PhysicalOutcome.ROLLED_BACK;
                }
            } catch (SQLException | RuntimeException failure) {
                error = failure;
                failureStage = active.stage;
                boolean uncertain = commitSent && !confirmedCommitFailure(failure);
                try {
                    db.rollback();
                    outcome = uncertain ? PhysicalOutcome.UNKNOWN_COMMIT_OUTCOME : PhysicalOutcome.ROLLED_BACK;
                } catch (SQLException cleanup) {
                    failure.addSuppressed(cleanup);
                    outcome = uncertain ? PhysicalOutcome.UNKNOWN_COMMIT_OUTCOME
                            : commitSent ? PhysicalOutcome.ROLLED_BACK : PhysicalOutcome.ROLLBACK_UNCONFIRMED;
                }
            } finally {
                head.databaseNanos = System.nanoTime() - transactionStart;
            }
        } catch (SQLException | RuntimeException failure) {
            if (error == null) {
                error = failure;
                failureStage = active.stage;
            } else {
                error.addSuppressed(failure);
            }
        }

        var sqlState = error instanceof SQLException sql ? sql.getSQLState() : null;
        var evidence = new BatchData(group.id(), group.course(), calls.size(), group.depth(), group.pickedNanos(), group.oldestWaitNanos(),
                group.decision(), outcome, failureStage, sqlState, error != null, System.nanoTime() - began);
        boolean committed = outcome == PhysicalOutcome.COMMITTED;
        var failure = error == null || committed ? null : new BatchFailure(outcome, error);
        for (int i = 0; i < calls.size(); i++) {
            var call = calls.get(i);
            var attempt = call.attempt;
            attempt.batch = new BatchMember(evidence, i + 1);
            attempt.committed = committed && call.rejection == null;
            if (failure != null) {
                attempt.reason = failure.getMessage();
                attempt.sqlState = sqlState;
            } else if (call.rejection != null) {
                attempt.reason = call.rejection.code().name();
            } else {
                attempt.reason = "COMMITTED";
                attempt.stage = Stage.COMMIT;
            }
        }
        for (var call : calls) call.publish(failure);
    }

    private static Set<Long> lockBatch(Connection db, CourseQueue.Group group, Attempt attempt)
            throws SQLException {
        long started = System.nanoTime();
        try {
            attempt.stage = Stage.LOCK_COURSE;
            if (!CourseRepository.lock(db, group.course())) return Set.of();
            attempt.courseLocks = 1;
            attempt.stage = Stage.LOCK_STUDENT;
            var ids = new TreeSet<Long>();
            for (var call : group.calls()) ids.add(call.resources.student());
            var locked = ids.size() == 1
                    ? (UserRepository.lockStudent(db, ids.first()) ? Set.of(ids.first()) : Set.<Long>of())
                    : new HashSet<>(UserRepository.lockStudents(db, ids));
            attempt.studentLocks = locked.size();
            return locked;
        } finally {
            attempt.lockNanos = System.nanoTime() - started;
        }
    }

    private static boolean confirmedCommitFailure(Exception failure) {
        if (!(failure instanceof SQLException sql) || sql.getSQLState() == null) return false;
        String state = sql.getSQLState();
        return state.startsWith("23") || (state.startsWith("40") && !state.equals("40003"));
    }

    private <T> T selected(Work<Resources> target, Selection<T> action, Trace evidence) throws SQLException {
        for (int number = 1; ; number++) {
            var attempt = new Attempt(number, evidence != null);
            if (evidence != null) evidence.attempts.add(attempt);
            try {
                return transaction(strategy == Strategy.B3 ? Connection.TRANSACTION_SERIALIZABLE
                        : Connection.TRANSACTION_READ_COMMITTED, attempt, db -> {
                    attempt.stage = Stage.TARGET;
                    var resources = target.execute(db);
                    attempt.resources = resources;
                    var versions = coordinate(db, resources, attempt);
                    attempt.stage = Stage.CHECK;
                    Work<T> mutation;
                    try {
                        mutation = action.validate(db, resources, attempt);
                    } catch (ApiFailure rejected) {
                        if (versions != null) {
                            attempt.stage = Stage.RECHECK;
                            signal(Stage.RECHECK, attempt);
                            if (!versions.equals(ResourceVersions.read(db, resources.course(), resources.student()))) {
                                throw new VersionConflict();
                            }
                        }
                        throw rejected;
                    }
                    signal(Stage.CHECK, attempt);
                    if (versions != null) advance(db, resources, versions, attempt);
                    return mutation.execute(db);
                });
            } catch (SQLException failure) {
                boolean transientFailure = strategy == Strategy.B2 && failure instanceof VersionConflict
                        || (strategy == Strategy.B2 || strategy == Strategy.B3) && "40P01".equals(failure.getSQLState())
                        || strategy == Strategy.B3 && ("40001".equals(failure.getSQLState()) || duplicateInsert(failure));
                if (!transientFailure) throw failure;
                if (number >= retry.attempts()) throw new Exhausted(attempt.reason, failure);
                long started = System.nanoTime();
                try {
                    Thread.sleep(Duration.ofNanos(retry.delay(number)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Interrupted during transaction retry", "57014", interrupted);
                } finally {
                    attempt.backoffNanos = System.nanoTime() - started;
                }
            }
        }
    }

    private ResourceVersions coordinate(Connection db, Resources resources, Attempt attempt) throws SQLException {
        switch (strategy) {
            case B1, B4 -> {
                long started = System.nanoTime();
                try {
                    attempt.stage = Stage.LOCK_COURSE;
                    requireResource(CourseRepository.lock(db, resources.course()));
                    attempt.courseLocks = 1;
                    attempt.stage = Stage.LOCK_STUDENT;
                    requireResource(UserRepository.lockStudent(db, resources.student()));
                    attempt.studentLocks = 1;
                } finally {
                    attempt.lockNanos = System.nanoTime() - started;
                }
            }
            case B2 -> {
                attempt.stage = Stage.VERSIONS;
                var versions = ResourceVersions.read(db, resources.course(), resources.student());
                requireResource(versions != null);
                return versions;
            }
            case B3 -> requireResource(UserRepository.isStudent(db, resources.student()));
            case P1_FIXED, P1_ADAPTIVE -> throw new IllegalStateException("Batch uses grouped resource locking");
        }
        return null;
    }

    private static void advance(Connection db, Resources resources, ResourceVersions versions, Attempt attempt)
            throws SQLException {
        attempt.stage = Stage.CAS_COURSE;
        if (!versions.advanceCourse(db, resources.course())) throw new VersionConflict();
        attempt.stage = Stage.CAS_STUDENT;
        if (!versions.advanceStudent(db, resources.student())) throw new VersionConflict();
    }

    private <T> T transaction(int isolation, Attempt attempt, Work<T> work) throws SQLException {
        long started = System.nanoTime();
        try (var db = source.getConnection()) {
            attempt.connectionNanos = System.nanoTime() - started;
            attempt.connectionAcquisitions = 1;
            db.setTransactionIsolation(isolation);
            db.setAutoCommit(false);
            attempt.physical = true;
            long execution = System.nanoTime();
            try {
                T result = work.execute(db);
                attempt.stage = Stage.COMMIT;
                signal(Stage.COMMIT, attempt);
                db.commit();
                attempt.committed = true;
                attempt.reason = "COMMITTED";
                return result;
            } catch (SQLException | RuntimeException error) {
                try {
                    db.rollback();
                } catch (SQLException rollback) {
                    error.addSuppressed(rollback);
                }
                throw error;
            } finally {
                attempt.databaseNanos = System.nanoTime() - execution;
            }
        } catch (SQLException | RuntimeException error) {
            failure(attempt, error);
            if (!attempt.physical) attempt.connectionNanos = System.nanoTime() - started;
            throw error;
        }
    }

    private void signal(Stage stage, Attempt attempt) throws SQLException {
        if (probe != null) probe.at(stage, attempt.resources, attempt.number);
    }

    private static void requireResource(boolean present) {
        if (!present) throw new ApiFailure(ApiFailure.Code.NOT_FOUND);
    }

    private static void failure(Attempt attempt, Exception error) {
        if (error instanceof ApiFailure rejected) {
            attempt.reason = rejected.code().name();
        } else if (error instanceof SQLException sql) {
            attempt.sqlState = sql.getSQLState();
            attempt.reason = switch (sql) {
                case VersionConflict ignored -> "OCC_VERSION_CONFLICT";
                case PSQLException pg when duplicateInsert(pg) -> "ACTIVE_UNIQUE_CONFLICT";
                default -> switch (sql.getSQLState()) {
                    case "40001" -> "SERIALIZATION_FAILURE";
                    case "40P01" -> "DEADLOCK";
                    case null, default -> "SQL_ERROR";
                };
            };
        } else {
            attempt.reason = "ERROR";
        }
    }

    private static boolean duplicateInsert(SQLException error) {
        return "23505".equals(error.getSQLState()) && error instanceof PSQLException pg
                && pg.getServerErrorMessage() != null
                && "uq_active_student_course".equals(pg.getServerErrorMessage().getConstraint());
    }

    public static boolean queueFull(Exception error) { return error instanceof CourseQueue.Full; }

    public int waiting(String course) { return queue.waiting(course); }

    public int maximumQueueWaiting() { return queue == null ? 0 : queue.maximumWaiting(); }

    @Override
    public void close() {
        if (queue != null) queue.close();
    }
}
