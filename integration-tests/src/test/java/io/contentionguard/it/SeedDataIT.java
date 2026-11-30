package io.contentionguard.it;

import org.junit.jupiter.api.Test;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static io.contentionguard.it.Phase1Database.connect;
import static io.contentionguard.it.Phase1Database.initialize;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeedDataIT {
    @Test
    void exampleMatchesTheOfficialStartingState() throws Exception {
        try (var db = connect()) {
            initialize(db, "example");
            assertAccount(db, "jia001", "Laoshi Jia", "ADMIN", "Jia12345");
            assertAccount(db, "seed_s1", "Seed Student 1", "STUDENT", "SeedStudent1");
            try (var query = db.prepareStatement("SELECT username FROM users WHERE username = ?")) {
                query.setString(1, "zhen001");
                try (var rows = query.executeQuery()) {
                    assertFalse(rows.next(), "C01 registers zhen001");
                }
            }
            assertEquals(List.of(
                    new Enrollment("C101", 2, "seed_s1", "Confirmed"),
                    new Enrollment("C102", 3, null, null),
                    new Enrollment("C103", 3, null, null),
                    new Enrollment("C104", 1, "seed_s1", "Confirmed")
            ), enrollments(db));
            assertWindow(db);
        }
    }

    @Test
    void demoMatchesTheOfficialStartingStateAndA501Order() throws Exception {
        try (var db = connect()) {
            initialize(db, "demo");
            assertAccount(db, "jia001", "Laoshi Jia", "ADMIN", "Jia12345");
            assertAccount(db, "zhen001", "Xuesheng Zhen", "STUDENT", "Zhen12345");
            assertAccount(db, "seed_s1", "Seed Student 1", "STUDENT", "SeedStudent1");
            assertAccount(db, "seed_s2", "Seed Student 2", "STUDENT", "SeedStudent2");
            assertAccount(db, "seed_s3", "Seed Student 3", "STUDENT", "SeedStudent3");
            assertEquals(List.of(
                    new Enrollment("C201", 3, "seed_s1", "Confirmed"),
                    new Enrollment("C201", 3, "zhen001", "Confirmed"),
                    new Enrollment("C202", 3, null, null),
                    new Enrollment("C203", 3, null, null),
                    new Enrollment("C204", 2, "seed_s1", "Confirmed"),
                    new Enrollment("C204", 2, "seed_s2", "Confirmed"),
                    new Enrollment("C204", 2, "seed_s3", "Pending")
            ), enrollments(db));
            assertWindow(db);
            try (var query = db.prepareStatement("""
                    SELECT pending.created_at, confirmed.decided_at
                    FROM course_applications AS pending
                    JOIN course_applications AS confirmed USING (course_id)
                    JOIN users AS student ON student.user_id = confirmed.student_id
                    WHERE pending.application_id = ? AND pending.course_id = 'C204'
                      AND pending.status = 'Pending' AND confirmed.status = 'Confirmed'
                      AND student.username = 'seed_s2'
                    """)) {
                query.setLong(1, 501);
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next(), "A501 is pending in C204 alongside the second confirmation");
                    assertTrue(rows.getObject(1, OffsetDateTime.class)
                            .isBefore(rows.getObject(2, OffsetDateTime.class)));
                }
            }
        }
    }

    private static void assertAccount(Connection db, String username, String name, String role, String password)
            throws Exception {
        try (var query = db.prepareStatement("SELECT full_name, role, password_hash FROM users WHERE username = ?")) {
            query.setString(1, username);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next(), username);
                assertEquals(name, rows.getString("full_name"));
                assertEquals(role, rows.getString("role"));

                String[] hash = rows.getString("password_hash").split("\\$", -1);
                assertEquals(4, hash.length);
                assertEquals("pbkdf2-sha256", hash[0]);
                int iterations = Integer.parseInt(hash[1]);
                assertEquals(100_000, iterations);
                byte[] salt = Base64.getDecoder().decode(hash[2]);
                byte[] expected = Base64.getDecoder().decode(hash[3]);
                assertEquals(16, salt.length);
                assertEquals(32, expected.length);
                var spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
                try {
                    byte[] actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec).getEncoded();
                    assertArrayEquals(expected, actual, username);
                } finally {
                    spec.clearPassword();
                }
            }
        }
    }

    private static void assertWindow(Connection db) throws SQLException {
        try (var query = db.prepareStatement("SELECT start_at, end_at, is_active FROM registration_periods");
             var rows = query.executeQuery()) {
            assertTrue(rows.next());
            assertTrue(rows.getObject("start_at", OffsetDateTime.class)
                    .isEqual(OffsetDateTime.parse("2026-11-25T00:00:00+08:00")));
            assertTrue(rows.getObject("end_at", OffsetDateTime.class)
                    .isEqual(OffsetDateTime.parse("2026-12-04T00:00:00+08:00")));
            assertTrue(rows.getBoolean("is_active"));
            assertFalse(rows.next());
        }
    }

    private static List<Enrollment> enrollments(Connection db) throws SQLException {
        try (var query = db.prepareStatement("""
                SELECT c.course_id, c.capacity, u.username, a.status
                FROM courses AS c
                LEFT JOIN course_applications AS a ON a.course_id = c.course_id
                LEFT JOIN users AS u ON u.user_id = a.student_id
                ORDER BY c.course_id, u.username
                """); var rows = query.executeQuery()) {
            List<Enrollment> result = new ArrayList<>();
            while (rows.next()) {
                result.add(new Enrollment(rows.getString(1), rows.getInt(2), rows.getString(3), rows.getString(4)));
            }
            return result;
        }
    }

    private record Enrollment(String course, int capacity, String username, String status) {
    }
}
