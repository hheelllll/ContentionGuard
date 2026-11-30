package io.contentionguard.it;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static io.contentionguard.it.OfficialAcceptance.*;
import static org.junit.jupiter.api.Assertions.*;

class OfficialExampleIT {
    private static final String TEMP_COURSE =
            "C_TMP|Database Topics|Fri 16:00-17:30|Teaching Building 105|%s|1|0/%d|0";
    private static final String COURSE_SNAPSHOT = "SELECT jsonb_agg(to_jsonb(c) ORDER BY course_id)::text FROM courses AS c";
    private static final List<String> FINAL_ENROLLMENT = List.of(
            "C101|Database Systems|1/2|0", "C102|Cloud Computing|0/3|0",
            "C103|Computer Networks|1/3|0", "C104|Operating Systems|1/1|0");

    @TempDir
    Path control;

    @Test
    void standardWorkflow() throws Throwable {
        try (var server = new Phase2Server(control)) {
            server.start("example");
            try (var student = new LiveCli(server); var admin = new LiveCli(server)) {
                student.awaitStartup();
                admin.awaitStartup();
                String period = server.scalar("SELECT period_id FROM registration_periods");
                String initialCourses = server.scalar(COURSE_SNAPSHOT);

                check("C01", "Register zhen001 as STUDENT", () -> {
                    lastLine(student.command("register zhen001", STUDENT_NAME, STUDENT_PASSWORD), "Registered zhen001 (STUDENT)");
                    assertEquals("Xuesheng Zhen|STUDENT", server.scalar("""
                            SELECT full_name || '|' || role FROM users WHERE username = 'zhen001'
                            """));
                });
                check("C02", "Student session established", () ->
                        lastLine(student.command("login zhen001", STUDENT_PASSWORD), "Logged in as zhen001 (STUDENT)"));
                check("C03", "Student telephone stored", () -> {
                    lastLine(student.command("profile 13800000001"), "Updated profile for zhen001");
                    assertEquals("13800000001", server.scalar("SELECT tel FROM users WHERE username = 'zhen001'"));
                });
                check("C04", "Show all four example courses with their seed details", () ->
                        courses(student.command("courses"),
                                "C101|Database Systems|Mon 09:00-10:30|Teaching Building 101|" + period + "|3|1/2|0",
                                "C102|Cloud Computing|Mon 10:00-11:30|Teaching Building 102|" + period + "|3|0/3|0",
                                "C103|Computer Networks|Tue 14:00-15:30|Teaching Building 103|" + period + "|3|0/3|0",
                                "C104|Operating Systems|Wed 09:00-10:30|Teaching Building 104|" + period + "|3|1/1|0"));
                long first = result("C05", "C101 application created as Pending", () -> {
                    long id = apply(student, "C101");
                    application(server, id, "C101", "zhen001", "Pending", null);
                    assertEquals("C101|Database Systems|1/2|1", enrollment(server).getFirst());
                    return id;
                });
                check("C06", "Student sees their Pending C101 application", () ->
                        applications(student.command("applications All"),
                                application(first, "C101 Database Systems", STUDENT_NAME, "Pending")));
                check("C07", "Separate administrator session established", () ->
                        lastLine(admin.command("login jia001", ADMIN_PASSWORD), "Logged in as jia001 (ADMIN)"));
                check("C08", "Administrator telephone stored", () -> {
                    lastLine(admin.command("profile 13900000002"), "Updated profile for jia001");
                    assertEquals("13900000002", server.scalar("SELECT tel FROM users WHERE username = 'jia001'"));
                });
                check("C09", "C_TMP created with ten places and zero applications", () -> {
                    courses(admin.command("admin add-course", "C_TMP", period, "Database Topics", "5",
                                    "16:00", "17:30", "Teaching Building 105", "1", "10"),
                            TEMP_COURSE.formatted(period, 10));
                    var actual = enrollment(server);
                    assertTrue(actual.contains("C_TMP|Database Topics|0/10|0"), actual::toString);
                });
                check("C10", "C_TMP capacity changed to twelve", () -> {
                    courses(admin.command("admin update-course C_TMP", "", "", "", "", "", "", "12"),
                            TEMP_COURSE.formatted(period, 12));
                    assertEquals("12", server.scalar("SELECT capacity FROM courses WHERE course_id = 'C_TMP'"));
                });
                check("C11", "C_TMP details show capacity twelve", () ->
                        courses(admin.command("course C_TMP"), TEMP_COURSE.formatted(period, 12)));
                check("C12", "C_TMP deleted, original courses unchanged", () -> {
                    lastLine(admin.command("admin delete-course C_TMP"), "Deleted C_TMP");
                    assertEquals(initialCourses, server.scalar(COURSE_SNAPSHOT));
                });
                check("C13", "Admin sees the Pending C101 application with student and course details", () ->
                        applications(admin.command("admin applications C101 Pending"),
                                application(first, "C101 Database Systems", STUDENT_NAME, "Pending")));
                check("C14", "C101 approved and reaches 2/2 Confirmed", () -> {
                    lastLine(admin.command("admin approve A" + first), "A" + first + " C101 Confirmed");
                    application(server, first, "C101", "zhen001", "Confirmed", "jia001");
                    assertEquals("C101|Database Systems|2/2|0", enrollment(server).getFirst());
                });
                check("C15", "Student sees C101 Confirmed", () ->
                        applications(student.command("applications All"),
                                application(first, "C101 Database Systems", STUDENT_NAME, "Confirmed")));
                long rejected = result("C16", "C103 application Pending, C101 remains Confirmed", () -> {
                    long id = apply(student, "C103");
                    application(server, id, "C103", "zhen001", "Pending", null);
                    application(server, first, "C101", "zhen001", "Confirmed", "jia001");
                    return id;
                });
                check("C17", "C103 Rejected and remains at zero Confirmed", () -> {
                    lastLine(admin.command("admin reject A" + rejected), "A" + rejected + " C103 Rejected");
                    application(server, rejected, "C103", "zhen001", "Rejected", "jia001");
                    assertEquals("C103|Computer Networks|0/3|0", enrollment(server).get(2));
                });
                check("C18", "C101 becomes Dropped, preserving its decision and reducing enrollment to 1/2", () -> {
                    String confirmed = server.applicationState(first);
                    lastLine(student.command("drop A" + first), "A" + first + " C101 Dropped");
                    assertEquals(confirmed.replace("Confirmed", "Dropped"), server.applicationState(first));
                    assertEquals("C101|Database Systems|1/2|0", enrollment(server).getFirst());
                });
                long reapplied = result("C19", "C103 reapplication has a new ID, with Rejected history retained", () -> {
                    long id = apply(student, "C103");
                    assertNotEquals(rejected, id);
                    application(server, id, "C103", "zhen001", "Pending", null);
                    application(server, rejected, "C103", "zhen001", "Rejected", "jia001");
                    return id;
                });
                check("C20", "C103 reapplication approved and enrollment becomes 1/3", () -> {
                    lastLine(admin.command("admin approve A" + reapplied), "A" + reapplied + " C103 Confirmed");
                    application(server, reapplied, "C103", "zhen001", "Confirmed", "jia001");
                    assertEquals("C103|Computer Networks|1/3|0", enrollment(server).get(2));
                });
                check("C21", "C103 is the student's only Confirmed course", () ->
                        applications(student.command("applications Confirmed"),
                                application(reapplied, "C103 Computer Networks", STUDENT_NAME, "Confirmed")));
                check("C22", "Final enrollment matches all four courses; no Pending or temporary course remains", () -> {
                    statistics(admin.command("admin statistics C101 C102 C103 C104"), FINAL_ENROLLMENT);
                    assertEquals(FINAL_ENROLLMENT, enrollment(server));
                    assertEquals("5", server.scalar("SELECT count(*) FROM course_applications"));
                    application(server, first, "C101", "zhen001", "Dropped", "jia001");
                    application(server, rejected, "C103", "zhen001", "Rejected", "jia001");
                    application(server, reapplied, "C103", "zhen001", "Confirmed", "jia001");
                });
                student.finish(0);
                admin.finish(0);
            }
        }
    }

    @ParameterizedTest(name = "{0}: {2}")
    @CsvSource({
            "C-E1, C102, TIME_CONFLICT",
            "C-E2, C104, COURSE_FULL",
            "C-E3, C101, DUPLICATE_APPLICATION",
            "C-E4, C101, WINDOW_CLOSED"
    })
    void boundaryCase(String id, String course, String code) throws Throwable {
        String expected = code + " (HTTP 409) with records and enrollment unchanged";
        if (id.equals("C-E1")) {
            expected += "; C101 Monday 09:00-10:30 overlaps C102 Monday 10:00-11:30";
        }
        check(id, expected, () -> {
            try (var server = new Phase2Server(control)) {
                server.start("example");
                try (var student = new LiveCli(server); var admin = new LiveCli(server)) {
                    student.awaitStartup();
                    admin.awaitStartup();
                    lastLine(student.command("register zhen001", STUDENT_NAME, STUDENT_PASSWORD), "Registered zhen001 (STUDENT)");
                    lastLine(student.command("login zhen001", STUDENT_PASSWORD), "Logged in as zhen001 (STUDENT)");
                    String command = "apply " + course;
                    if (id.equals("C-E2")) {
                        assertEquals("C104|Operating Systems|1/1|0", enrollment(server).getLast());
                    } else {
                        lastLine(admin.command("login jia001", ADMIN_PASSWORD), "Logged in as jia001 (ADMIN)");
                        long confirmed = apply(student, "C101");
                        lastLine(admin.command("admin approve A" + confirmed), "A" + confirmed + " C101 Confirmed");
                        application(server, confirmed, "C101", "zhen001", "Confirmed", "jia001");
                        if (id.equals("C-E1")) {
                            String period = server.scalar("SELECT period_id FROM registration_periods");
                            courses(student.command("course C101"),
                                    "C101|Database Systems|Mon 09:00-10:30|Teaching Building 101|" + period + "|3|2/2|0");
                            courses(student.command("course C102"),
                                    "C102|Cloud Computing|Mon 10:00-11:30|Teaching Building 102|" + period + "|3|0/3|0");
                        } else if (id.equals("C-E4")) {
                            closeWindow(server);
                            command = "drop A" + confirmed;
                        }
                    }
                    failedOperation(server, student, command, code);
                    student.finish(1);
                    admin.finish(0);
                }
            }
        });
    }

    private static void closeWindow(Phase2Server server) throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        assertEquals(1, server.update("""
                UPDATE registration_periods
                SET start_at = (?::date::timestamp AT TIME ZONE 'Asia/Shanghai'),
                    end_at = (?::date::timestamp AT TIME ZONE 'Asia/Shanghai')
                """, today.minusDays(10), today));
    }
}
