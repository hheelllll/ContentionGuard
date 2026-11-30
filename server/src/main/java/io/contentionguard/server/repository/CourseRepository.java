package io.contentionguard.server.repository;

import io.contentionguard.common.ApiDtos.Course;
import io.contentionguard.common.ApiDtos.Enrollment;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;

public final class CourseRepository {
    public record Offering(String courseId, int periodId, String title, int dayOfWeek, LocalTime startTime,
                           LocalTime endTime, String location, int credits, int capacity) {}

    private static final String COURSE_VIEW = """
            SELECT c.*,
                   COUNT(a.application_id) FILTER (WHERE a.status = 'Confirmed') AS confirmed_count,
                   COUNT(a.application_id) FILTER (WHERE a.status = 'Pending') AS pending_count
            FROM courses AS c LEFT JOIN course_applications AS a USING (course_id)
            """;
    private static final String STATISTICS = Sql.resource("enrollment_statistics.sql");

    private CourseRepository() {
    }

    public static List<Course> list(Connection db, Integer periodId) throws SQLException {
        return Sql.list(db, COURSE_VIEW + """
                CROSS JOIN (VALUES (CAST(? AS integer))) AS filter(period_id)
                WHERE filter.period_id IS NULL OR c.period_id = filter.period_id
                GROUP BY c.course_id ORDER BY c.course_id
                """, CourseRepository::view, periodId);
    }

    public static Course details(Connection db, String courseId) throws SQLException {
        return Sql.one(db, COURSE_VIEW + "WHERE c.course_id = ? GROUP BY c.course_id",
                CourseRepository::view, courseId);
    }

    public static boolean lock(Connection db, String courseId) throws SQLException {
        return Sql.one(db, "SELECT course_id FROM courses WHERE course_id = ? FOR UPDATE",
                row -> row.getString(1), courseId) != null;
    }

    public static Offering offering(Connection db, String courseId) throws SQLException {
        return Sql.one(db, "SELECT * FROM courses WHERE course_id = ?", CourseRepository::offering, courseId);
    }

    public record Window(int periodId, Instant checked, Instant start, Instant end, boolean active) {
        public boolean open() {
            return active && !checked.isBefore(start) && checked.isBefore(end);
        }
    }

    public static Window window(Connection db, int periodId) throws SQLException {
        return Sql.one(db, """
                SELECT clock_timestamp(), start_at, end_at, is_active
                FROM registration_periods WHERE period_id = ?
                """, row -> new Window(periodId, row.getObject(1, OffsetDateTime.class).toInstant(),
                row.getObject(2, OffsetDateTime.class).toInstant(), row.getObject(3, OffsetDateTime.class).toInstant(),
                row.getBoolean(4)), periodId);
    }

    public static void insert(Connection db, Offering course) throws SQLException {
        Sql.update(db, """
                INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time,
                                     location, credits, capacity)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, course.courseId(), course.periodId(), course.title(), course.dayOfWeek(), course.startTime(),
                course.endTime(), course.location(), course.credits(), course.capacity());
    }

    public static void update(Connection db, Offering course) throws SQLException {
        Sql.update(db, """
                UPDATE courses SET title = ?, day_of_week = ?, start_time = ?, end_time = ?,
                                   location = ?, credits = ?, capacity = ?
                WHERE course_id = ?
                """, course.title(), course.dayOfWeek(), course.startTime(), course.endTime(), course.location(),
                course.credits(), course.capacity(), course.courseId());
    }

    public static void delete(Connection db, String courseId) throws SQLException {
        Sql.update(db, "DELETE FROM courses WHERE course_id = ?", courseId);
    }

    public static List<Enrollment> statistics(Connection db, List<String> courseIds) throws SQLException {
        var ids = courseIds.isEmpty() ? null : db.createArrayOf("varchar", courseIds.toArray(String[]::new));
        try {
            return Sql.list(db, STATISTICS, row -> new Enrollment(row.getString("course_id"), row.getString("title"),
                    row.getInt("capacity"), row.getLong("confirmed_count"), row.getLong("pending_count")), ids);
        } finally {
            if (ids != null) {
                ids.free();
            }
        }
    }

    private static Offering offering(ResultSet row) throws SQLException {
        return new Offering(row.getString("course_id"), row.getInt("period_id"), row.getString("title"),
                row.getInt("day_of_week"), row.getObject("start_time", LocalTime.class),
                row.getObject("end_time", LocalTime.class), row.getString("location"),
                row.getInt("credits"), row.getInt("capacity"));
    }

    private static Course view(ResultSet row) throws SQLException {
        var course = offering(row);
        return new Course(course.courseId(), course.periodId(), course.title(), course.dayOfWeek(),
                course.startTime().toString(), course.endTime().toString(), course.location(), course.credits(),
                course.capacity(), row.getLong("confirmed_count"), row.getLong("pending_count"));
    }
}
