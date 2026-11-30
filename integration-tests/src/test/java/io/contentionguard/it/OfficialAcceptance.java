package io.contentionguard.it;

import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingSupplier;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

final class OfficialAcceptance {
    static final String STUDENT_NAME = "Xuesheng Zhen";
    static final String STUDENT_PASSWORD = "Zhen12345";
    static final String ADMIN_PASSWORD = "Jia12345";
    private static final Pattern CREATED_APPLICATION = Pattern.compile("A([1-9][0-9]*) Pending");
    private static final String COURSE_HEADER = "Course ID|Title|Day / Time|Location|Period|Credits|Confirmed / Capacity|Pending";
    private static final String ENROLLMENT_HEADER = "Course ID|Title|Confirmed / Capacity|Pending";
    private static final String APPLICATION_HEADER = "Application ID|Course|Student|Status";

    private OfficialAcceptance() {
    }

    static void check(String id, String expected, Executable action) throws Throwable {
        result(id, expected, () -> {
            action.execute();
            return null;
        });
    }

    static <T> T result(String id, String expected, ThrowingSupplier<T> action) throws Throwable {
        try {
            T value = action.get();
            System.out.printf("[OFFICIAL-CASE] PASS %s %s%n", id, expected);
            return value;
        } catch (Throwable failure) {
            String actual = failure.toString().replaceAll("\\R", " | ");
            System.out.printf("[OFFICIAL-CASE] FAIL %s expected=%s; actual=%s%n", id, expected, actual);
            throw failure;
        }
    }

    static void lastLine(String response, String expected) {
        assertEquals(expected, response.lines().reduce((first, last) -> last).orElse(""), response);
    }

    static long apply(LiveCli student, String course) throws Exception {
        String response = student.command("apply " + course);
        var id = CREATED_APPLICATION.matcher(response);
        assertTrue(id.matches(), () -> "Expected a CLI-generated ID and Pending status, received: " + response);
        return Long.parseLong(id.group(1));
    }

    static void courses(String response, String... expected) {
        table(response, COURSE_HEADER, List.of(expected));
    }

    static void applications(String response, String... expected) {
        table(response, APPLICATION_HEADER, List.of(expected));
    }

    static void statistics(String response, List<String> expected) {
        table(response, ENROLLMENT_HEADER, expected);
    }

    private static void table(String response, String header, List<String> expected) {
        var table = response.lines().map(line -> line.strip().replaceAll(" {2,}", "|"))
                .dropWhile(line -> !line.equals(header)).toList();
        assertFalse(table.isEmpty(), () -> "Missing table heading " + header + ": " + response);
        assertEquals(expected, table.subList(1, table.size()), response);
    }

    static String application(long id, String course, String studentName, String status) {
        return "A" + id + "|" + course + "|" + studentName + "|" + status;
    }

    static void application(Phase2Server server, long id, String course, String user, String status, String decider)
            throws Exception {
        String expected = course + "|" + user + "|" + status + "|true|"
                + (decider == null ? "false|-" : "true|" + decider);
        assertEquals(expected, server.scalar("""
                SELECT concat_ws('|', a.course_id, student.username, a.status, (a.created_at IS NOT NULL)::text,
                                 (a.decided_at IS NOT NULL)::text, COALESCE(admin.username, '-'))
                FROM course_applications AS a JOIN users AS student ON student.user_id = a.student_id
                LEFT JOIN users AS admin ON admin.user_id = a.decided_by
                WHERE a.application_id = ?
                """, id), "Database application A" + id);
    }

    static String applicationSnapshot(Phase2Server server) throws Exception {
        return server.scalar("""
                SELECT COALESCE(jsonb_agg(to_jsonb(a) ORDER BY a.application_id)::text, '[]')
                FROM course_applications AS a
                """);
    }

    static List<String> enrollment(Phase2Server server) throws Exception {
        try (var connection = server.independentConnection();
             var query = connection.prepareStatement(Phase1Database.sql("queries/enrollment_statistics.sql"))) {
            query.setArray(1, null);
            try (var rows = query.executeQuery()) {
                var result = new ArrayList<String>();
                while (rows.next()) {
                    result.add("%s|%s|%d/%d|%d".formatted(rows.getString("course_id"), rows.getString("title"),
                            rows.getLong("confirmed_count"), rows.getInt("capacity"), rows.getLong("pending_count")));
                }
                return result;
            }
        }
    }

    static void failedOperation(Phase2Server server, LiveCli client, String command, String code) throws Exception {
        var before = applicationSnapshot(server);
        var enrollment = enrollment(server);
        assertEquals(code + " (HTTP 409)", client.command(command));
        assertEquals(before, applicationSnapshot(server), "Application rows changed after " + command);
        assertEquals(enrollment, enrollment(server), "Enrollment changed after " + command);
    }
}
