package io.contentionguard.server.transaction;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;

import io.contentionguard.server.transaction.JdbcTransactions.BatchCall;

/** Per-course FIFO with one in-flight transaction and a shared executor. */
final class CourseQueue implements AutoCloseable {
    record Submission<T>(CompletableFuture<T> result, int depth) {}
    record Group(long id, String course, int depth, long pickedNanos, long oldestWaitNanos, BatchPolicy.Decision decision,
                 List<BatchCall<?>> calls) {}

    @FunctionalInterface
    interface Batches { void execute(Group group); }

    static final class Full extends SQLException {
        Full() { super("QUEUE_FULL"); }
    }

    private record Entry(Runnable single, BatchCall<?> batch) {}

    private static final class Lane {
        final ArrayDeque<Entry> pending = new ArrayDeque<>();
        int inFlight;
    }

    private final Map<String, Lane> lanes = new HashMap<>();
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private final int capacity;
    private final BatchPolicy policy;
    private final Batches batches;
    private int outstanding, waiting, maximumWaiting;
    private long nextGroup;
    private boolean closed;

    CourseQueue(int capacity) { this(capacity, null, null); }

    CourseQueue(int capacity, BatchPolicy policy, Batches batches) {
        if (capacity < 1) throw new IllegalArgumentException("Queue capacity must be positive");
        this.capacity = capacity;
        this.policy = policy;
        this.batches = batches;
    }

    <T> Submission<T> submit(String course, Callable<T> work) throws Full {
        var result = new CompletableFuture<T>();
        int depth = enqueue(course, new Entry(() -> {
            try {
                result.complete(work.call());
            } catch (Exception | Error failure) {
                result.completeExceptionally(failure);
            }
        }, null));
        return new Submission<>(result, depth);
    }

    <T> Submission<T> submit(BatchCall<T> call) throws Full {
        return new Submission<>(call.result, enqueue(call.resources.course(), new Entry(null, call)));
    }

    private synchronized int enqueue(String course, Entry entry) throws Full {
        if (closed) throw new IllegalStateException("Course queue is closed");
        if (outstanding == capacity) throw new Full();

        var lane = lanes.computeIfAbsent(course, ignored -> new Lane());
        int depth = lane.pending.size() + lane.inFlight;
        lane.pending.addLast(entry);
        outstanding++;
        waiting++;
        if (lane.inFlight == 0) dispatch(course, lane);
        maximumWaiting = Math.max(maximumWaiting, waiting);
        return depth;
    }

    static <T> T await(Submission<T> submission) throws SQLException {
        try {
            return submission.result().join();
        } catch (CompletionException failure) {
            switch (failure.getCause()) {
                case SQLException sql -> throw sql;
                case RuntimeException runtime -> throw runtime;
                case Error error -> throw error;
                default -> throw new IllegalStateException(failure.getCause());
            }
        }
    }

    synchronized int maximumWaiting() { return maximumWaiting; }

    synchronized int waiting(String course) {
        var lane = lanes.get(course);
        return lane == null ? 0 : lane.pending.size();
    }

    private void dispatch(String course, Lane lane) {
        if (batches == null) {
            var next = lane.pending.removeFirst();
            launch(course, lane, 1, next.single);
            return;
        }
        long now = System.nanoTime();
        int depth = lane.pending.size();
        long oldest = now - lane.pending.getFirst().batch.enqueued;
        var decision = policy.choose(course, depth, now, oldest);
        int size = Math.min(depth, decision.limit());
        var calls = new ArrayList<BatchCall<?>>(size);
        for (int i = 0; i < size; i++) calls.add(lane.pending.removeFirst().batch);
        var group = new Group(++nextGroup, course, depth, now, oldest, decision, calls);
        launch(course, lane, size, () -> {
            try {
                batches.execute(group);
            } catch (RuntimeException | Error failure) {
                for (var call : calls) call.result.completeExceptionally(failure);
            }
        });
    }

    private void launch(String course, Lane lane, int size, Runnable task) {
        lane.inFlight = size;
        waiting -= size;
        workers.execute(() -> {
            try {
                task.run();
            } finally {
                finished(course, lane, size);
            }
        });
    }

    private synchronized void finished(String course, Lane lane, int size) {
        outstanding -= size;
        if (lane.pending.isEmpty()) {
            if (policy != null) policy.idle(course, System.nanoTime());
            lanes.remove(course);
        } else {
            dispatch(course, lane);
        }
        if (closed && outstanding == 0) drained.complete(null);
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            if (outstanding == 0) drained.complete(null);
        }
        drained.join();
        workers.close();
    }
}
