package io.contentionguard.it;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BusinessIT {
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
    void authenticatesSeedAccountsAndRegistersOnlyStudents() throws Exception {
        server.call("GET", "/api/courses", null, null).error(401, "UNAUTHENTICATED");
        server.call("GET", "/api/courses", "unknown-token", null).error(401, "UNAUTHENTICATED");
        server.call("POST", "/api/auth/login", null, Map.of("username", "zhen001", "password", "wrong"))
                .error(401, "INVALID_CREDENTIALS");
        var student = server.call("POST", "/api/auth/login", null,
                Map.of("username", "zhen001", "password", "Zhen12345")).expect(200);
        var admin = server.call("POST", "/api/auth/login", null,
                Map.of("username", "jia001", "password", "Jia12345")).expect(200);
        assertEquals("STUDENT", student.path("user").path("role").asText());
        assertEquals("ADMIN", admin.path("user").path("role").asText());
        assertFalse(student.path("user").has("passwordHash"));
        assertFalse(admin.path("user").has("password_hash"));
        String studentToken = student.path("token").asText();
        String adminToken = admin.path("token").asText();
        assertNotEquals(studentToken, adminToken);
        server.call("GET", "/api/admin/applications", studentToken, null).error(403, "FORBIDDEN");
        server.call("POST", "/api/applications", adminToken, Map.of("courseId", "C203")).error(403, "FORBIDDEN");
        assertEquals("5", appCount());

        server.call("POST", "/api/users/register", null,
                Map.of("username", "newuser", "fullName", "New Student", "password", "NewPassword", "role", "ADMIN"))
                .error(400, "INVALID_REQUEST");
        server.call("POST", "/api/users/register", null,
                Map.of("username", "newuser", "fullName", "New Student", "password", 123456))
                .error(400, "INVALID_REQUEST");
        assertEquals("0", server.scalar("SELECT count(*) FROM users WHERE username = 'newuser'"));

        var registration = Map.of("username", "newuser", "fullName", "New Student", "password", "NewPassword");
        var user = server.call("POST", "/api/users/register", null, registration).expect(201);
        assertEquals("STUDENT", user.path("role").asText());
        assertFalse(user.has("passwordHash"));
        String stored = server.scalar("SELECT password_hash FROM users WHERE username = 'newuser'");
        assertTrue(stored.startsWith("pbkdf2-sha256$100000$"));
        server.call("POST", "/api/users/register", null, registration).error(409, "DUPLICATE_USERNAME");
        assertEquals(stored, server.scalar("SELECT password_hash FROM users WHERE username = 'newuser'"));
        var login = server.login("newuser", "NewPassword");
        assertEquals("newuser", server.call("PATCH", "/api/me", login, Map.of("tel", "13800000001"))
                .expect(200).path("username").asText());
        server.call("PATCH", "/api/me", adminToken, Map.of("tel", "13900000002")).expect(200);
        assertEquals("13800000001|13900000002", server.scalar("""
                SELECT (SELECT tel FROM users WHERE username = 'newuser') || '|' ||
                       (SELECT tel FROM users WHERE username = 'jia001')
                """));
    }

    @Test
    void enforcesCourseCrudAndDatabaseConstraintErrors() throws Exception {
        String admin = admin();
        String student = zhen();
        var listed = server.call("GET", "/api/courses?periodId=1", student, null).expect(200);
        assertEquals(4, listed.size());
        assertEquals(0, server.call("GET", "/api/courses?periodId=99", student, null).expect(200).size());
        var target = course("C_TMP", 1, 5, "16:00", "17:30", 1, 10);
        server.call("POST", "/api/admin/courses", student, target).error(403, "FORBIDDEN");
        server.call("POST", "/api/admin/courses", admin, course("C_TMP", 999, 5, "16:00", "17:30", 1, 10))
                .error(400, "INVALID_REQUEST");
        server.call("POST", "/api/admin/courses", admin, course("C_TMP", 1, 5, "17:30", "16:00", 1, 10))
                .error(400, "INVALID_REQUEST");
        assertEquals("0", server.scalar("SELECT count(*) FROM courses WHERE course_id = 'C_TMP'"));
        var created = server.call("POST", "/api/admin/courses", admin, target).expect(201);
        assertEquals(0, created.path("confirmedCount").asInt());
        assertEquals(0, created.path("pendingCount").asInt());
        server.call("POST", "/api/admin/courses", admin, target).error(409, "DUPLICATE_COURSE");
        assertEquals("10", server.scalar("SELECT capacity FROM courses WHERE course_id = 'C_TMP'"));
        server.call("PATCH", "/api/admin/courses/C_TMP", admin, Map.of("periodId", 2))
                .error(400, "INVALID_REQUEST");
        server.call("PATCH", "/api/admin/courses/C_TMP", admin, Map.of("capacity", 12)).expect(200);
        assertEquals(12, server.call("GET", "/api/courses/C_TMP", student, null).expect(200).path("capacity").asInt());
        server.call("DELETE", "/api/admin/courses/C_TMP", admin, null).expect(204);
        server.call("GET", "/api/courses/C_TMP", student, null).error(404, "NOT_FOUND");
        assertEquals("0", server.scalar("SELECT count(*) FROM courses WHERE course_id = 'C_TMP'"));
        server.call("DELETE", "/api/admin/courses/C201", admin, null).error(409, "COURSE_IN_USE");
        assertEquals("2", server.scalar("SELECT count(*) FROM course_applications WHERE course_id = 'C201'"));
    }

    @Test
    void appliesWithCourseCapacityAndHalfOpenConfirmedTimeChecks() throws Exception {
        String student = zhen();
        String admin = admin();
        applyError(student, "C201", "DUPLICATE_APPLICATION");
        applyError(student, "C202", "TIME_CONFLICT");
        applyError(student, "C204", "COURSE_FULL");
        assertEquals("5", appCount());

        add(admin, course("C205", 1, 1, "10:30", "12:00", 1, 5));
        add(admin, course("C206", 1, 1, "11:00", "12:30", 1, 5));
        assertTrue(server.apply(student, "C205") > 501);
        server.apply(student, "C206");
        applyError(student, "C205", "DUPLICATE_APPLICATION");
        assertEquals("7", appCount());
        var details = server.call("GET", "/api/courses/C205", student, null).expect(200);
        assertEquals(0, details.path("confirmedCount").asInt());
        assertEquals(1, details.path("pendingCount").asInt());
        assertEquals(2, server.call("GET", "/api/me/applications?status=Pending", student, null).expect(200).size());
        assertEquals(3, server.call("GET", "/api/me/applications", student, null).expect(200).size());
    }

    @Test
    void checksCreditAtSubmissionAndAgainWhenApproving() throws Exception {
        String student = zhen();
        String admin = admin();
        server.update("UPDATE users SET max_credits = 3 WHERE username = 'zhen001'");
        applyError(student, "C203", "CREDIT_LIMIT_EXCEEDED");
        assertEquals("5", appCount());
        server.update("UPDATE users SET max_credits = 6 WHERE username = 'zhen001'");
        add(admin, course("C207", 1, 4, "09:00", "10:00", 3, 5));
        long pending = server.apply(student, "C203");
        long other = server.apply(student, "C207");
        server.decide(admin, other, "APPROVE").expect(200);
        String before = server.applicationState(pending);
        server.decide(admin, pending, "APPROVE").error(409, "CREDIT_LIMIT_EXCEEDED");
        assertEquals(before, server.applicationState(pending));
        assertEquals("(Pending,,)", before);
    }

    @Test
    void timeAndCreditsAreIsolatedByRegistrationPeriod() throws Exception {
        String student = zhen();
        String admin = admin();
        server.update("UPDATE users SET max_credits = 3 WHERE username = 'zhen001'");
        int period = Integer.parseInt(server.scalar("""
                INSERT INTO registration_periods (term_name, start_at, end_at)
                VALUES ('Other period', clock_timestamp() - INTERVAL '1 day', clock_timestamp() + INTERVAL '1 day')
                RETURNING period_id
                """));
        add(admin, course("C301", period, 1, "09:15", "10:15", 3, 3));
        long id = server.apply(student, "C301");
        assertEquals("Confirmed", server.decide(admin, id, "APPROVE").expect(200).path("status").asText());
        assertEquals(1, server.call("GET", "/api/courses?periodId=" + period, student, null).expect(200).size());
        assertEquals("2", server.scalar("""
                SELECT count(*) FROM course_applications a JOIN users u ON u.user_id=a.student_id
                WHERE u.username='zhen001' AND a.status='Confirmed'
                """));
    }

    @Test
    void protectsDecisionOwnershipAndKeepsTerminalHistoryOnReapply() throws Exception {
        String admin = admin();
        String student = zhen();
        String otherStudent = server.login("seed_s3", "SeedStudent3");
        server.scalar("SELECT setval(pg_get_serial_sequence('course_applications', 'application_id'), 2147483647)");
        long id = server.apply(student, "C203");
        assertTrue(id > Integer.MAX_VALUE);
        var pending = server.call("GET", "/api/admin/applications?courseId=C203&status=Pending", admin, null).expect(200);
        assertEquals(id, pending.get(0).path("applicationId").asLong());
        assertEquals("Xuesheng Zhen", pending.get(0).path("studentName").asText());

        String fullBefore = server.applicationState(501);
        server.decide(admin, 501, "APPROVE").error(409, "COURSE_FULL");
        assertEquals("(Pending,,)", fullBefore);
        assertEquals(fullBefore, server.applicationState(501));
        assertEquals("2", server.scalar("SELECT count(*) FROM course_applications WHERE course_id='C204' AND status='Confirmed'"));
        server.drop(student, id).error(409, "INVALID_STATE");
        assertEquals("(Pending,,)", server.applicationState(id));
        var approved = server.decide(admin, id, "APPROVE").expect(200);
        assertEquals("Confirmed", approved.path("status").asText());
        String confirmedState = server.applicationState(id);
        assertFalse(approved.path("decidedAt").isNull());
        assertEquals(Long.parseLong(server.scalar("SELECT user_id FROM users WHERE username='jia001'")),
                approved.path("decidedBy").asLong());
        server.decide(admin, id, "APPROVE").error(409, "INVALID_STATE");
        server.drop(otherStudent, id).error(403, "FORBIDDEN");
        assertEquals(confirmedState, server.applicationState(id));

        var dropped = server.drop(student, id).expect(200);
        assertEquals("Dropped", dropped.path("status").asText());
        assertEquals(approved.path("decidedAt"), dropped.path("decidedAt"));
        assertEquals(approved.path("decidedBy"), dropped.path("decidedBy"));
        String droppedState = server.applicationState(id);
        server.drop(student, id).error(409, "INVALID_STATE");
        long second = server.apply(student, "C203");
        assertNotEquals(id, second);
        assertEquals(droppedState, server.applicationState(id));
        var rejected = server.decide(admin, second, "REJECT").expect(200);
        assertEquals("Rejected", rejected.path("status").asText());
        assertFalse(rejected.path("decidedAt").isNull());
        assertEquals(approved.path("decidedBy"), rejected.path("decidedBy"));
        String rejectedState = server.applicationState(second);
        server.call("DELETE", "/api/admin/courses/C203", admin, null).error(409, "COURSE_IN_USE");
        long third = server.apply(student, "C203");
        assertNotEquals(second, third);
        assertEquals(rejectedState, server.applicationState(second));
        assertEquals("(Pending,,)", server.applicationState(third));
    }

    @Test
    void closedWindowPreventsAllApplicationWrites() throws Exception {
        String admin = admin();
        String student = zhen();
        long id = server.applicationId("zhen001", "C201");
        String confirmed = server.applicationState(id);
        String pending = server.applicationState(501);
        server.update("""
                UPDATE registration_periods SET start_at=clock_timestamp() - INTERVAL '2 days',
                    end_at=clock_timestamp() - INTERVAL '1 day'
                """);
        applyError(student, "C203", "WINDOW_CLOSED");
        server.decide(admin, 501, "APPROVE").error(409, "WINDOW_CLOSED");
        server.decide(admin, 501, "REJECT").error(409, "WINDOW_CLOSED");
        server.drop(student, id).error(409, "WINDOW_CLOSED");
        assertEquals(confirmed, server.applicationState(id));
        assertEquals(pending, server.applicationState(501));
        assertEquals("5", appCount());
        server.update("UPDATE registration_periods SET end_at=clock_timestamp() + INTERVAL '1 day', is_active=false");
        applyError(student, "C203", "WINDOW_CLOSED");
        assertEquals("5", appCount());
    }

    @Test
    void rollsBackScheduleCreditAndCapacityEditsThatBreakEnrollmentRules() throws Exception {
        String student = zhen();
        String admin = admin();
        server.decide(admin, server.apply(student, "C203"), "APPROVE").expect(200);
        server.update("UPDATE users SET max_credits=6 WHERE username='zhen001'");

        server.call("PATCH", "/api/admin/courses/C201", admin, Map.of("capacity", 1)).error(409, "COURSE_FULL");
        server.call("PATCH", "/api/admin/courses/C201", admin,
                Map.of("dayOfWeek", 2, "startTime", "14:30", "endTime", "16:00", "title", "Must roll back"))
                .error(409, "TIME_CONFLICT");
        assertEquals("(1,09:00:00,10:30:00,3,\"Database Systems\")",
                server.scalar("SELECT ROW(day_of_week, start_time, end_time, capacity, title)::text FROM courses WHERE course_id='C201'"));

        server.call("PATCH", "/api/admin/courses/C203", admin, Map.of("credits", 4))
                .error(409, "CREDIT_LIMIT_EXCEEDED");
        assertEquals("3", server.scalar("SELECT credits FROM courses WHERE course_id='C203'"));
        server.call("PATCH", "/api/admin/courses/C203", admin, Map.of("credits", 2)).expect(200);
        server.call("PATCH", "/api/admin/courses/C203", admin,
                Map.of("credits", 3, "dayOfWeek", 1, "startTime", "10:30", "endTime", "12:00")).expect(200);
        server.call("PATCH", "/api/admin/courses/C201", admin, Map.of("capacity", 2)).expect(200);
        assertEquals("(1,10:30:00,12:00:00,3)",
                server.scalar("SELECT ROW(day_of_week, start_time, end_time, credits)::text FROM courses WHERE course_id='C203'"));
    }

    @Test
    void reportsTheOfficialStatisticsAndRetainsZeroApplicationCourses() throws Exception {
        String admin = admin();
        server.decide(admin, server.apply(zhen(), "C203"), "APPROVE").expect(200);
        var all = server.call("GET", "/api/admin/enrollment-statistics", admin, null).expect(200);
        assertEquals(4, all.size());
        stats(all.get(0), "C201", 3, 2, 0);
        stats(all.get(1), "C202", 3, 0, 0);
        stats(all.get(2), "C203", 3, 1, 0);
        stats(all.get(3), "C204", 2, 2, 1);
        var filtered = server.call("GET", "/api/admin/enrollment-statistics?courseId=C204&courseId=C202&courseId=C204",
                admin, null).expect(200);
        assertEquals(2, filtered.size());
        assertEquals(all.get(1), filtered.get(0));
        assertEquals(all.get(3), filtered.get(1));
    }

    @Test
    void separateClientProcessesLogInApplyAndApproveWithSessionState() throws Exception {
        String student = server.cli("student", """
                login zhen001
                Zhen12345
                courses
                apply C202
                apply C203
                applications Pending
                logout
                courses
                exit
                """, 1);
        long id = server.applicationId("zhen001", "C203");
        assertTrue(student.contains("Logged in as zhen001 (STUDENT)"));
        assertTrue(student.contains("Teaching Building 203") && student.contains("Confirmed / Capacity"));
        assertTrue(student.contains("TIME_CONFLICT (HTTP 409)"));
        assertTrue(student.contains("A" + id + " Pending"));
        assertTrue(student.contains("UNAUTHENTICATED (HTTP 401)"));
        assertFalse(student.contains("Zhen12345"));
        assertEquals("(Pending,,)", server.applicationState(id));

        String admin = server.cli("admin", """
                login jia001
                Jia12345
                admin applications * Pending
                admin approve A501
                admin approve A%d
                admin statistics C202 C203
                exit
                """.formatted(id), 1);
        assertTrue(admin.contains("Logged in as jia001 (ADMIN)"));
        assertTrue(admin.contains("COURSE_FULL (HTTP 409)"), admin);
        assertTrue(admin.contains("A" + id + " C203 Confirmed"), admin);
        assertTrue(admin.contains("Cloud Computing"));
        assertFalse(admin.contains("Jia12345"));
        assertEquals("(Pending,,)", server.applicationState(501));
        assertTrue(server.applicationState(id).startsWith("(Confirmed,"));
    }

    private static void stats(JsonNode row, String id, int capacity, int confirmed, int pending) {
        assertEquals(id, row.path("courseId").asText());
        assertEquals(capacity, row.path("capacity").asInt());
        assertEquals(confirmed, row.path("confirmedCount").asInt());
        assertEquals(pending, row.path("pendingCount").asInt());
    }

    private String zhen() throws Exception {
        return server.login("zhen001", "Zhen12345");
    }

    private String admin() throws Exception {
        return server.login("jia001", "Jia12345");
    }

    private String appCount() throws Exception {
        return server.scalar("SELECT count(*) FROM course_applications");
    }

    private void applyError(String token, String course, String code) throws Exception {
        server.call("POST", "/api/applications", token, Map.of("courseId", course)).error(409, code);
    }

    private void add(String token, Map<String, Object> course) throws Exception {
        server.call("POST", "/api/admin/courses", token, course).expect(201);
    }

    private static Map<String, Object> course(String id, int period, int day, String start, String end,
                                              int credits, int capacity) {
        return Map.of("courseId", id, "periodId", period, "title", "Temporary Course", "dayOfWeek", day,
                "startTime", start, "endTime", end, "location", "Teaching Building 105",
                "credits", credits, "capacity", capacity);
    }
}
