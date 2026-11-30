package io.contentionguard.server.repository;

import io.contentionguard.common.ApiDtos.Role;
import io.contentionguard.common.ApiDtos.User;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.List;
import java.util.Set;

public final class UserRepository {
    public record Account(User user, String passwordHash) {}

    private static final String COLUMNS = "user_id, username, full_name, role, tel";

    private UserRepository() {
    }

    public static User register(Connection db, String username, String passwordHash, String fullName)
            throws SQLException {
        return Sql.one(db, """
                INSERT INTO users (username, password_hash, full_name, role)
                VALUES (?, ?, ?, 'STUDENT') RETURNING
                """ + COLUMNS, UserRepository::user, username, passwordHash, fullName);
    }

    public static Account account(Connection db, String username) throws SQLException {
        return Sql.one(db, "SELECT " + COLUMNS + ", password_hash FROM users WHERE username = ?",
                row -> new Account(user(row), row.getString("password_hash")), username);
    }

    public static User updateTel(Connection db, long userId, String phone) throws SQLException {
        return Sql.one(db, "UPDATE users SET tel = ? WHERE user_id = ? RETURNING " + COLUMNS,
                UserRepository::user, phone, userId);
    }

    public static List<Long> lockStudents(Connection db, Set<Long> students) throws SQLException {
        var ids = db.createArrayOf("int8", students.toArray(Long[]::new));
        try {
            return Sql.list(db, """
                    SELECT user_id, max_credits FROM users
                    WHERE user_id = ANY(?) AND role = 'STUDENT'
                    ORDER BY user_id ASC FOR UPDATE
                    """, row -> row.getLong("user_id"), ids);
        } finally {
            ids.free();
        }
    }

    public static boolean isStudent(Connection db, long studentId) throws SQLException {
        return Sql.one(db, "SELECT user_id FROM users WHERE user_id = ? AND role = 'STUDENT'",
                row -> row.getLong(1), studentId) != null;
    }

    public static boolean lockStudent(Connection db, long studentId) throws SQLException {
        return Sql.one(db, "SELECT user_id FROM users WHERE user_id = ? AND role = 'STUDENT' FOR UPDATE",
                row -> row.getLong(1), studentId) != null;
    }

    public static List<Long> lockConfirmedStudents(Connection db, String courseId) throws SQLException {
        return Sql.list(db, """
                SELECT u.user_id
                FROM users AS u JOIN course_applications AS a ON a.student_id = u.user_id
                WHERE a.course_id = ? AND a.status = 'Confirmed'
                ORDER BY u.user_id FOR UPDATE OF u
                """, row -> row.getLong(1), courseId);
    }

    public static int maxCredits(Connection db, long studentId) throws SQLException {
        return Sql.one(db, "SELECT max_credits FROM users WHERE user_id = ?", row -> row.getInt(1), studentId);
    }

    private static User user(ResultSet row) throws SQLException {
        return new User(row.getLong("user_id"), row.getString("username"), row.getString("full_name"),
                Role.valueOf(row.getString("role")), row.getString("tel"));
    }
}
