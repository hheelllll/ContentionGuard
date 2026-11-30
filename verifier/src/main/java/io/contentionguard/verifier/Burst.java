package io.contentionguard.verifier;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class Burst {
    private Burst() {}

    public static <T> List<T> run(List<Callable<T>> tasks) throws Exception {
        var ready = new CountDownLatch(tasks.size());
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<T>>();
            for (var task : tasks) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new TimeoutException("Start gate timed out");
                    return task.call();
                }));
            }
            try {
                if (!ready.await(5, TimeUnit.SECONDS)) throw new TimeoutException("Workers did not reach start gate");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                start.countDown();
                var results = new ArrayList<T>();
                for (var future : futures) results.add(future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
                return results;
            } finally {
                for (var future : futures) if (!future.isDone()) future.cancel(true);
            }
        }
    }
}
