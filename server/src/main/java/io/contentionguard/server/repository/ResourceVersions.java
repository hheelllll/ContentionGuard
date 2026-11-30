package io.contentionguard.server.repository;

import java.sql.Connection;
import java.sql.SQLException;

public record ResourceVersions(long course, long student) {
    public static ResourceVersions read(Connection db, String course, long student) throws SQLException {
        return Sql.one(db, """
                SELECT c.version, u.version FROM courses c CROSS JOIN users u
                WHERE c.course_id = ? AND u.user_id = ? AND u.role = 'STUDENT'
                """, row -> new ResourceVersions(row.getLong(1), row.getLong(2)), course, student);
    }

    public boolean advanceCourse(Connection db, String id) throws SQLException {
        return Sql.update(db, "UPDATE courses SET version = version + 1 WHERE course_id = ? AND version = ?",
                id, course) == 1;
    }

    public boolean advanceStudent(Connection db, long id) throws SQLException {
        return Sql.update(db, "UPDATE users SET version = version + 1 WHERE user_id = ? AND version = ?",
                id, student) == 1;
    }
}
