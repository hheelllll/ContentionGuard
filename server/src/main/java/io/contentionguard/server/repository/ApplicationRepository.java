package io.contentionguard.server.repository;

import io.contentionguard.common.ApiDtos.Application;
import io.contentionguard.common.ApiDtos.CreatedApplication;
import io.contentionguard.common.ApiDtos.Status;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

public final class ApplicationRepository {
    public record Target(long studentId, String courseId) {}

    public record State(long id, long student, String course, Status status, Instant createdAt,
                        Instant decidedAt, Long decidedBy) {
        public static State from(Application application) {
            return new State(application.applicationId(), application.studentId(), application.courseId(), application.status(),
                    OffsetDateTime.parse(application.createdAt()).toInstant(),
                    application.decidedAt() == null ? null : OffsetDateTime.parse(application.decidedAt()).toInstant(),
                    application.decidedBy());
        }

        public static State from(CreatedApplication application, long student, String course) {
            return new State(application.applicationId(), student, course, application.status(),
                    OffsetDateTime.parse(application.createdAt()).toInstant(), null, null);
        }
    }

    private static final String CREATE = Sql.resource("create_application.sql");
    private static final String CONFLICT = Sql.resource("check_time_conflict.sql");
    private static final String STUDENT_APPLICATIONS = Sql.resource("student_applications.sql");
    private static final String COURSE_PENDING = Sql.resource("course_pending_applications.sql");
    private static final String CONFIRMED_CREDITS = Sql.resource("student_confirmed_credits.sql");
    private static final String COURSE_CONFIRMED = Sql.resource("course_confirmed_students.sql");
    private static final String APPLICATION_VIEW = """
            SELECT a.*, u.full_name AS student_name, c.title AS course_title
            FROM course_applications AS a
            JOIN users AS u ON u.user_id = a.student_id
            JOIN courses AS c ON c.course_id = a.course_id
            """;

    private ApplicationRepository() {
    }

    public static Target target(Connection db, long id) throws SQLException {
        return Sql.one(db, "SELECT student_id, course_id FROM course_applications WHERE application_id = ?",
                row -> new Target(row.getLong(1), row.getString(2)), id);
    }

    public static State state(Connection db, long id) throws SQLException {
        return Sql.one(db, """
                SELECT application_id, student_id, course_id, status, created_at, decided_at, decided_by
                FROM course_applications WHERE application_id = ?
                """, row -> {
            var decided = row.getObject(6, OffsetDateTime.class);
            return new State(row.getLong(1), row.getLong(2), row.getString(3), Status.valueOf(row.getString(4)),
                    row.getObject(5, OffsetDateTime.class).toInstant(), decided == null ? null : decided.toInstant(),
                    row.getObject(7, Long.class));
        }, id);
    }

    public static boolean activeExists(Connection db, long studentId, String courseId) throws SQLException {
        return Sql.one(db, """
                SELECT EXISTS (SELECT 1 FROM course_applications
                               WHERE student_id = ? AND course_id = ? AND status IN ('Pending', 'Confirmed'))
                """, row -> row.getBoolean(1), studentId, courseId);
    }

    public static long countConfirmed(Connection db, String courseId) throws SQLException {
        return Sql.one(db, "SELECT COUNT(*) FROM course_applications WHERE course_id = ? AND status = 'Confirmed'",
                row -> row.getLong(1), courseId);
    }

    public static boolean conflicts(Connection db, long studentId, String courseId) throws SQLException {
        return Sql.one(db, CONFLICT, row -> row.getBoolean(1), studentId, courseId);
    }

    public static long confirmedCredits(Connection db, long studentId, int periodId) throws SQLException {
        return Sql.one(db, CONFIRMED_CREDITS, row -> row.getLong(1), studentId, periodId);
    }

    public static CreatedApplication create(Connection db, long studentId, String courseId, Instant checkedAt)
            throws SQLException {
        return Sql.one(db, CREATE, row -> new CreatedApplication(row.getLong("application_id"),
                Status.valueOf(row.getString("status")), Sql.timeStamp(row, "created_at")), studentId, courseId, checkedAt.atOffset(ZoneOffset.UTC));
    }

    public static int decide(Connection db, long id, Status result, long adminId, Instant checkedAt) throws SQLException {
        return Sql.update(db, """
                UPDATE course_applications SET status = ?, decided_at = ?, decided_by = ?
                WHERE application_id = ? AND status = 'Pending'
                """, result.name(), checkedAt.atOffset(ZoneOffset.UTC), adminId, id);
    }

    public static int drop(Connection db, long id) throws SQLException {
        return Sql.update(db, """
                UPDATE course_applications SET status = 'Dropped' WHERE application_id = ? AND status = 'Confirmed'
                """, id);
    }

    public static Application details(Connection db, long id) throws SQLException {
        return Sql.one(db, APPLICATION_VIEW + "WHERE a.application_id = ?", ApplicationRepository::view, id);
    }

    public static List<Application> list(Connection db, Long studentId, String courseId, Status status)
            throws SQLException {
        if (studentId != null && courseId == null && status == null) {
            return Sql.list(db, STUDENT_APPLICATIONS, ApplicationRepository::view, studentId);
        }
        if (studentId == null && courseId != null && status == Status.Pending) {
            return Sql.list(db, COURSE_PENDING, ApplicationRepository::view, courseId);
        }
        if (studentId == null && courseId != null && status == Status.Confirmed) {
            return Sql.list(db, COURSE_CONFIRMED, ApplicationRepository::view, courseId);
        }
        return Sql.list(db, APPLICATION_VIEW + """
                CROSS JOIN (VALUES (CAST(? AS bigint), CAST(? AS varchar), CAST(? AS varchar)))
                    AS filter(student_id, course_id, status)
                WHERE (filter.student_id IS NULL OR a.student_id = filter.student_id)
                  AND (filter.course_id IS NULL OR a.course_id = filter.course_id)
                  AND (filter.status IS NULL OR a.status = filter.status)
                ORDER BY a.application_id
                """, ApplicationRepository::view, studentId, courseId, status == null ? null : status.name());
    }

    private static Application view(ResultSet row) throws SQLException {
        return new Application(row.getLong("application_id"), row.getLong("student_id"),
                row.getString("student_name"), row.getString("course_id"), row.getString("course_title"),
                Status.valueOf(row.getString("status")), Sql.timeStamp(row, "created_at"),
                Sql.timeStamp(row, "decided_at"), row.getObject("decided_by", Long.class));
    }
}
