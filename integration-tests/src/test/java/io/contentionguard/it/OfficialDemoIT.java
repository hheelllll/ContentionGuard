package io.contentionguard.it;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.contentionguard.it.OfficialAcceptance.*;
import static org.junit.jupiter.api.Assertions.*;

class OfficialDemoIT {
    private static final List<String> FINAL_ENROLLMENT = List.of(
            "C201|Database Systems|2/3|0", "C202|Cloud Computing|0/3|0",
            "C203|Computer Networks|1/3|0", "C204|Operating Systems|2/2|1");

    @TempDir
    Path control;

    @Test
    void demoWorkflow() throws Throwable {
        try (var server = new Phase2Server(control)) {
            server.start("demo");
            try (var student = new LiveCli(server); var admin = new LiveCli(server)) {
                student.awaitStartup();
                admin.awaitStartup();
                long confirmed = server.applicationId("zhen001", "C201");
                String period = server.scalar("SELECT period_id FROM registration_periods");
                long started = System.nanoTime();

                check("C-U1", "Seeded student session established", () ->
                        lastLine(student.command("login zhen001", STUDENT_PASSWORD), "Logged in as zhen001 (STUDENT)"));
                check("C-U2", "C201 is the student's only initial selection and is Confirmed", () -> {
                    applications(student.command("applications All"),
                            application(confirmed, "C201 Database Systems", STUDENT_NAME, "Confirmed"));
                    application(server, confirmed, "C201", "zhen001", "Confirmed", "jia001");
                });
                check("C-U3", "Show all four demo courses with their seed details", () ->
                        courses(student.command("courses"),
                                "C201|Database Systems|Mon 09:00-10:30|Teaching Building 201|" + period + "|3|2/3|0",
                                "C202|Cloud Computing|Mon 10:00-11:30|Teaching Building 202|" + period + "|3|0/3|0",
                                "C203|Computer Networks|Tue 14:00-15:30|Teaching Building 203|" + period + "|3|0/3|0",
                                "C204|Operating Systems|Wed 09:00-10:30|Teaching Building 204|" + period + "|3|2/2|1"));
                check("C-U4", "C202 TIME_CONFLICT (HTTP 409), application rows unchanged", () -> {
                    failedOperation(server, student, "apply C202", "TIME_CONFLICT");
                    assertTimeConflict(server);
                });
                check("C-U5", "C204 COURSE_FULL (HTTP 409), application rows unchanged", () ->
                        failedOperation(server, student, "apply C204", "COURSE_FULL"));
                long pending = result("C-U6", "C203 Pending created with a generated ID, Confirmed count still zero", () -> {
                    long id = apply(student, "C203");
                    application(server, id, "C203", "zhen001", "Pending", null);
                    assertEquals("C203|Computer Networks|0/3|1", enrollment(server).get(2));
                    System.out.printf("[OFFICIAL-SQL] C-U6 application_id=%d status=Pending created_at=present%n", id);
                    return id;
                });
                check("C-U7", "Student sees C201 Confirmed and C203 Pending", () ->
                        applications(student.command("applications All"),
                                application(confirmed, "C201 Database Systems", STUDENT_NAME, "Confirmed"),
                                application(pending, "C203 Computer Networks", STUDENT_NAME, "Pending")));
                check("C-A1", "Separate seeded administrator session established", () ->
                        lastLine(admin.command("login jia001", ADMIN_PASSWORD), "Logged in as jia001 (ADMIN)"));
                check("C-A2", "Admin sees Pending A501 and the new C203 application", () ->
                        applications(admin.command("admin applications * Pending"),
                                application(501, "C204 Operating Systems", "Seed Student 3", "Pending"),
                                application(pending, "C203 Computer Networks", STUDENT_NAME, "Pending")));
                check("C-A3", "A501 approval returns COURSE_FULL (HTTP 409), with status and decision fields unchanged", () -> {
                    application(server, 501, "C204", "seed_s3", "Pending", null);
                    assertEquals("C204|Operating Systems|2/2|1", enrollment(server).getLast());
                    failedOperation(server, admin, "admin approve A501", "COURSE_FULL");
                });
                check("C-A4", "C203 becomes Confirmed with the administrator's decision recorded", () -> {
                    lastLine(admin.command("admin approve A" + pending), "A" + pending + " C203 Confirmed");
                    application(server, pending, "C203", "zhen001", "Confirmed", "jia001");
                });
                check("C-A5", "Confirmed C203 roster contains only Xuesheng Zhen", () ->
                        applications(admin.command("admin applications C203 Confirmed"),
                                application(pending, "C203 Computer Networks", STUDENT_NAME, "Confirmed")));
                check("C-A6", "All four course totals match SQL; final state preserves enrollment invariants", () -> {
                    statistics(admin.command("admin statistics C201 C202 C203 C204"), FINAL_ENROLLMENT);
                    List<String> actual = enrollment(server);
                    assertEquals(FINAL_ENROLLMENT, actual);
                    assertFinalState(server);
                    System.out.println("[OFFICIAL-SQL] C-A6 " + String.join("; ", actual));
                });
                long workflowMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                student.finish(1);
                admin.finish(1);
                System.out.printf("[OFFICIAL-TIMING] Demo cases=13 cli_ms=%d workflow_ms=%d student_exit=1 admin_exit=1%n",
                        TimeUnit.NANOSECONDS.toMillis(student.commandNanos() + admin.commandNanos()), workflowMillis);
            }
        }
    }

    private static void assertTimeConflict(Phase2Server server) throws Exception {
        long studentId = Long.parseLong(server.scalar("SELECT user_id FROM users WHERE username = 'zhen001'"));
        try (var connection = server.independentConnection();
             var query = connection.prepareStatement(Phase1Database.sql("queries/check_time_conflict.sql"))) {
            query.setLong(1, studentId);
            query.setString(2, "C202");
            try (var row = query.executeQuery()) {
                assertTrue(row.next());
                assertTrue(row.getBoolean("has_conflict"));
            }
        }
        System.out.println("[OFFICIAL-SQL] C-U4 C201 vs C202 has_conflict=true");
    }

    private static void assertFinalState(Phase2Server server) throws Exception {
        application(server, 501, "C204", "seed_s3", "Pending", null);
        assertEquals("C201,C203", server.scalar("""
                SELECT string_agg(a.course_id, ',' ORDER BY a.course_id)
                FROM course_applications AS a JOIN users AS u ON u.user_id = a.student_id
                WHERE u.username = 'zhen001' AND a.status = 'Confirmed'
                """));
        assertEquals("0", server.scalar("""
                SELECT count(*) FROM (
                    SELECT c.course_id FROM courses AS c
                    JOIN course_applications AS a USING (course_id) WHERE a.status = 'Confirmed'
                    GROUP BY c.course_id, c.capacity HAVING count(*) > c.capacity
                ) AS over_capacity
                """), "Courses over capacity");
        assertEquals("0", server.scalar("""
                SELECT count(*) FROM (
                    SELECT student_id, course_id FROM course_applications
                    WHERE status IN ('Pending', 'Confirmed')
                    GROUP BY student_id, course_id HAVING count(*) > 1
                ) AS duplicates
                """), "Duplicate active applications");
        assertEquals("0", server.scalar("""
                WITH confirmed AS (
                    SELECT a.student_id, c.* FROM course_applications AS a
                    JOIN courses AS c USING (course_id) WHERE a.status = 'Confirmed'
                )
                SELECT count(*) FROM confirmed AS a JOIN confirmed AS b
                  ON a.student_id = b.student_id AND a.course_id < b.course_id
                  AND a.period_id = b.period_id AND a.day_of_week = b.day_of_week
                  AND a.start_time < b.end_time AND b.start_time < a.end_time
                """), "Confirmed schedule conflicts");
        assertEquals("0", server.scalar("""
                SELECT count(*) FROM (
                    SELECT a.student_id, c.period_id
                    FROM course_applications AS a JOIN courses AS c USING (course_id)
                    JOIN users AS u ON u.user_id = a.student_id WHERE a.status = 'Confirmed'
                    GROUP BY a.student_id, c.period_id, u.max_credits HAVING sum(c.credits) > u.max_credits
                ) AS over_credit_limit
                """), "Confirmed credit limit violations");
    }
}
