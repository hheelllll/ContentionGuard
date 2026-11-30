package io.contentionguard.server.transaction;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CourseQueueTest {
    @Test
    void fifoIsBoundedAndAnotherCourseRunsInParallel() throws Exception {
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var order = new ArrayList<Integer>();
        try (var queue = new CourseQueue(4)) {
            var first = queue.submit("A", () -> {
                running.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                order.add(1);
                return 1;
            });
            try {
                assertTrue(running.await(5, TimeUnit.SECONDS));
                var second = queue.submit("A", () -> order.add(2));
                var third = queue.submit("A", () -> order.add(3));
                assertEquals(1, second.depth());
                assertEquals(2, third.depth());
                assertEquals(2, queue.maximumWaiting());
                var otherRunning = new CountDownLatch(1);
                var other = queue.submit("B", () -> {
                    otherRunning.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    return 4;
                });
                assertTrue(otherRunning.await(5, TimeUnit.SECONDS));
                assertThrows(CourseQueue.Full.class, () -> queue.submit("A", () -> 5));
                assertFalse(second.result().isDone());
                release.countDown();
                assertEquals(4, other.result().get(5, TimeUnit.SECONDS));
                assertEquals(1, first.result().get(5, TimeUnit.SECONDS));
                assertTrue(third.result().get(5, TimeUnit.SECONDS));
                assertEquals(List.of(1, 2, 3), order);
            } finally {
                release.countDown();
            }
        }
    }
}
