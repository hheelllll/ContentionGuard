package io.contentionguard.it;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static io.contentionguard.it.Phase1Database.connect;
import static io.contentionguard.it.Phase1Database.initialize;
import static io.contentionguard.it.Phase1Database.sql;
import static io.contentionguard.it.Phase1Database.update;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreSqlIT {
    @Test
    void timeConflictUsesOnlyCoursesInTheTargetPeriod() throws Exception {
        try (var db = connect()) {
            initialize(db, "demo");
            long student = zhenId(db);
            assertTrue(hasConflict(db, student, "C202"), "C201 overlaps C202");
            assertFalse(hasConflict(db, student, "C203"));
            assertEquals(1, update(db, """
                    WITH next_period AS (
                        INSERT INTO registration_periods (term_name, start_at, end_at)
                        SELECT 'Next period', start_at + INTERVAL '1 month', end_at + INTERVAL '1 month'
                        FROM registration_periods WHERE term_name = 'Demo Test Set'
                        RETURNING period_id
                    )
                    INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time,
                                         location, credits, capacity)
                    SELECT ?, p.period_id, c.title, c.day_of_week, c.start_time, c.end_time,
                           c.location, c.credits, c.capacity
                    FROM courses AS c CROSS JOIN next_period AS p WHERE c.course_id = ?
                    """, "NEXT-C202", "C202"));
            assertFalse(hasConflict(db, student, "NEXT-C202"));
        }
    }

    @Test
    void timeConflictAllowsAdjacentConfirmedAndOverlappingPendingCourses() throws Exception {
        try (var db = connect()) {
            initialize(db, "demo");
            long student = zhenId(db);
            assertEquals(1, update(db, """
                    INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time,
                                         location, credits, capacity)
                    SELECT ?, period_id, 'Adjacent course', day_of_week, end_time, TIME '12:00',
                           location, credits, capacity
                    FROM courses WHERE course_id = ?
                    """, "C205", "C201"));
            assertFalse(hasConflict(db, student, "C205"), "C201 ends when C205 starts");
            createApplication(db, student, "C202");
            assertFalse(hasConflict(db, student, "C205"), "Pending C202 overlaps C205");
        }
    }

    @Test
    void createsAPendingApplicationAfterA501() throws Exception {
        try (var db = connect()) {
            initialize(db, "demo");
            long id = createApplication(db, zhenId(db), "C203");
            assertTrue(id > 501, "Demo sequence must advance past A501");
        }
    }

    @Test
    void statisticsCountConfirmedAndPendingSeparatelyAndKeepEmptyCourses() throws Exception {
        try (var db = connect()) {
            initialize(db, "demo");
            long application = createApplication(db, zhenId(db), "C203");
            assertEquals(1, update(db, """
                    UPDATE course_applications
                    SET status = 'Confirmed', decided_at = NOW(),
                        decided_by = (SELECT user_id FROM users WHERE username = 'jia001')
                    WHERE application_id = ? AND status = 'Pending'
                    """, application));

            var c201 = new Statistics("C201", "Database Systems", 3, 2, 0);
            var c202 = new Statistics("C202", "Cloud Computing", 3, 0, 0);
            var c203 = new Statistics("C203", "Computer Networks", 3, 1, 0);
            var c204 = new Statistics("C204", "Operating Systems", 2, 2, 1);
            assertEquals(List.of(c201, c202, c203, c204), statistics(db, null));
            assertEquals(List.of(c202, c204), statistics(db, new String[]{"C204", "C202"}));
        }
    }

    private static long zhenId(Connection db) throws SQLException {
        try (var query = db.prepareStatement("SELECT user_id FROM users WHERE username = ?")) {
            query.setString(1, "zhen001");
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }
    }

    private static boolean hasConflict(Connection db, long student, String target) throws Exception {
        try (var query = db.prepareStatement(sql("queries/check_time_conflict.sql"))) {
            query.setLong(1, student);
            query.setString(2, target);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getBoolean("has_conflict");
            }
        }
    }

    private static long createApplication(Connection db, long student, String course) throws Exception {
        try (var query = db.prepareStatement(sql("queries/create_application.sql"))) {
            var checkedAt = java.time.OffsetDateTime.parse("2026-01-20T00:00:00Z");
            query.setLong(1, student);
            query.setString(2, course);
            query.setObject(3, checkedAt);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals("Pending", rows.getString("status"));
                assertEquals(checkedAt, rows.getObject("created_at", java.time.OffsetDateTime.class));
                return rows.getLong("application_id");
            }
        }
    }

    private static List<Statistics> statistics(Connection db, String[] courseIds) throws Exception {
        var filter = courseIds == null ? null : db.createArrayOf("varchar", courseIds);
        try (var query = db.prepareStatement(sql("queries/enrollment_statistics.sql"))) {
            query.setArray(1, filter);
            try (var rows = query.executeQuery()) {
                List<Statistics> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new Statistics(rows.getString("course_id"), rows.getString("title"),
                            rows.getInt("capacity"), rows.getLong("confirmed_count"), rows.getLong("pending_count")));
                }
                return result;
            }
        } finally {
            if (filter != null) {
                filter.free();
            }
        }
    }

    private record Statistics(String course, String title, int capacity, long confirmed, long pending) {
    }
}
