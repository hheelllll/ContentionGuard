package io.contentionguard.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class B1ConcurrencyIT {
    @TempDir Path control;
    private Phase2Server server;

    @BeforeEach
    void startServer() throws Exception {
        server = new Phase2Server(control);
        server.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        server.close();
    }

    @Test
    @Timeout(15)
    void twoStudentsCompeteForOneRemainingSeat() throws Exception {
        String admin = server.login("jia001", "Jia12345");
        String firstStudent = server.login("zhen001", "Zhen12345");
        String secondStudent = server.login("seed_s1", "SeedStudent1");
        server.update("UPDATE courses SET capacity = 1 WHERE course_id = 'C203'");
        long first = server.apply(firstStudent, "C203");
        long second = server.apply(secondStudent, "C203");

        race(admin, first, second, "SELECT course_id FROM courses WHERE course_id = ? FOR UPDATE",
                "C203", "COURSE_FULL");
        assertEquals("1", server.scalar("""
                SELECT count(*) FROM course_applications WHERE course_id = 'C203' AND status = 'Confirmed'
                """));
    }

    @Test
    @Timeout(15)
    void overlappingApprovalsForOneStudentCannotBothCommit() throws Exception {
        String admin = server.login("jia001", "Jia12345");
        String student = server.login("seed_s3", "SeedStudent3");
        long first = server.apply(student, "C201");
        long second = server.apply(student, "C202");

        race(admin, first, second, "SELECT user_id FROM users WHERE username = ? FOR UPDATE",
                "seed_s3", "TIME_CONFLICT");
        assertEquals("1", server.scalar("""
                SELECT count(*) FROM course_applications a JOIN users u ON u.user_id = a.student_id
                WHERE u.username = 'seed_s3' AND a.course_id IN ('C201', 'C202') AND a.status = 'Confirmed'
                """));
    }

    private void race(String admin, long first, long second, String lockSql, String value, String error)
            throws Exception {
        try (var executor = Executors.newFixedThreadPool(2); var blocker = server.independentConnection()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement(lockSql)) {
                lock.setString(1, value);
                try (var rows = lock.executeQuery()) {
                    assertTrue(rows.next());
                }
            }
            int blockerPid;
            try (var query = blocker.prepareStatement("SELECT pg_backend_pid()"); var rows = query.executeQuery()) {
                assertTrue(rows.next());
                blockerPid = rows.getInt(1);
            }

            var ready = new CountDownLatch(2);
            var begin = new CountDownLatch(1);
            var replies = List.of(first, second).stream().map(id -> executor.submit(() -> {
                ready.countDown();
                assertTrue(begin.await(3, TimeUnit.SECONDS));
                return server.decide(admin, id, "APPROVE");
            })).toList();
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            begin.countDown();
            assertBothConnectionsAreWaiting(blockerPid);
            blocker.commit();

            var left = replies.get(0).get(6, TimeUnit.SECONDS);
            var right = replies.get(1).get(6, TimeUnit.SECONDS);
            assertEquals(1, List.of(left, right).stream().filter(reply -> reply.status() == 200).count());
            boolean leftWon = left.status() == 200;
            var winner = leftWon ? left : right;
            var loser = leftWon ? right : left;
            long winnerId = leftWon ? first : second;
            long loserId = leftWon ? second : first;
            var committed = winner.expect(200);
            assertEquals(winnerId, committed.path("applicationId").asLong());
            assertEquals("Confirmed", committed.path("status").asText());
            loser.error(409, error);
            assertTrue(server.applicationState(winnerId).startsWith("(Confirmed,"));
            assertEquals("(Pending,,)", server.applicationState(loserId));
        }
    }

    private void assertBothConnectionsAreWaiting(int rootPid) throws Exception {
        // An observer holds the contended row. The server transactions never wait at a barrier.
        String blockers = """
                WITH RECURSIVE waiting(pid) AS (
                    VALUES (CAST(? AS int))
                    UNION
                    SELECT activity.pid FROM pg_stat_activity AS activity
                    JOIN waiting ON waiting.pid = ANY(pg_blocking_pids(activity.pid))
                    WHERE activity.datname = current_database()
                )
                SELECT count(*) FROM waiting WHERE pid <> ?
                """;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        String count;
        do {
            count = server.scalar(blockers, rootPid, rootPid);
            if ("2".equals(count)) {
                return;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertEquals("2", count, "Expected two distinct PostgreSQL backends blocked on the observed row");
    }
}
