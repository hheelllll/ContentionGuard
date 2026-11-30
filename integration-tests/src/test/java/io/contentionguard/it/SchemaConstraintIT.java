package io.contentionguard.it;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;
import java.time.LocalTime;
import java.util.stream.Stream;

import static io.contentionguard.it.Phase1Database.connect;
import static io.contentionguard.it.Phase1Database.initialize;
import static io.contentionguard.it.Phase1Database.update;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchemaConstraintIT {
    private static final String INSERT_APPLICATION = """
            INSERT INTO course_applications (student_id, course_id, status)
            VALUES ((SELECT user_id FROM users WHERE username = 'seed_s1'), ?, ?)
            """;

    @ParameterizedTest(name = "{0} returns SQLSTATE {1}")
    @MethodSource("invalidWrites")
    void databaseRejectsInvalidWrites(String caseName, String sqlState, String sql, Object[] parameters)
            throws Exception {
        try (var db = connect()) {
            initialize(db, "example");
            var failure = assertThrows(SQLException.class, () -> update(db, sql, parameters), caseName);
            assertEquals(sqlState, failure.getSQLState(), caseName);
        }
    }

    @ParameterizedTest(name = "{0} blocks a second Pending application")
    @ValueSource(strings = {"Pending", "Confirmed"})
    void rejectsSecondActiveApplication(String existingStatus) throws Exception {
        try (var db = connect()) {
            initialize(db, "example");
            assertEquals(1, update(db, INSERT_APPLICATION, "C102", existingStatus));
            var failure = assertThrows(SQLException.class,
                    () -> update(db, INSERT_APPLICATION, "C102", "Pending"));
            assertEquals("23505", failure.getSQLState());
        }
    }

    @ParameterizedTest(name = "{0} history survives a new Pending application")
    @ValueSource(strings = {"Rejected", "Dropped"})
    void allowsReapplicationWithTerminalHistory(String history) throws Exception {
        try (var db = connect()) {
            initialize(db, "example");
            assertEquals(1, update(db, INSERT_APPLICATION, "C102", history));
            assertEquals(1, update(db, INSERT_APPLICATION, "C102", "Pending"));
            try (var query = db.prepareStatement("""
                    SELECT a.status
                    FROM course_applications AS a
                    JOIN users AS u ON u.user_id = a.student_id
                    WHERE u.username = 'seed_s1' AND a.course_id = ?
                    ORDER BY a.application_id
                    """)) {
                query.setString(1, "C102");
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(history, rows.getString(1));
                    assertTrue(rows.next());
                    assertEquals("Pending", rows.getString(1));
                    assertFalse(rows.next());
                }
            }
        }
    }

    private static Stream<Arguments> invalidWrites() {
        return Stream.of(
                invalid("duplicate username", "23505", """
                        INSERT INTO users (username, password_hash, full_name, role)
                        SELECT username, password_hash, full_name, role FROM users WHERE username = ?
                        """, "jia001"),
                invalid("duplicate course ID", "23505", """
                        INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time,
                                             location, credits, capacity)
                        SELECT course_id, period_id, title, day_of_week, start_time, end_time,
                               location, credits, capacity
                        FROM courses WHERE course_id = ?
                        """, "C101"),
                invalid("missing student FK", "23503",
                        "INSERT INTO course_applications (student_id, course_id) VALUES (?, ?)",
                        Long.MAX_VALUE, "C102"),
                invalid("missing course FK", "23503", INSERT_APPLICATION, "NO-SUCH-COURSE", "Pending"),
                invalid("missing period FK", "23503", """
                        INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time,
                                             location, credits, capacity)
                        SELECT 'MISSING-PERIOD', ?, title, day_of_week, start_time, end_time,
                               location, credits, capacity
                        FROM courses WHERE course_id = 'C102'
                        """, Integer.MAX_VALUE),
                invalid("delete referenced course", "23503", "DELETE FROM courses WHERE course_id = ?", "C101"),
                invalid("delete referenced student", "23503", "DELETE FROM users WHERE username = ?", "seed_s1"),
                invalid("unrecognized application status", "23514", INSERT_APPLICATION, "C102", "Approved"),
                invalid("zero capacity", "23514", "UPDATE courses SET capacity = ? WHERE course_id = ?", 0, "C101"),
                invalid("negative capacity", "23514",
                        "UPDATE courses SET capacity = ? WHERE course_id = ?", -1, "C101"),
                invalid("equal course times", "23514",
                        "UPDATE courses SET start_time = ? WHERE course_id = ?", LocalTime.of(10, 30), "C101"),
                invalid("reversed course times", "23514",
                        "UPDATE courses SET start_time = ? WHERE course_id = ?", LocalTime.of(10, 31), "C101"),
                invalid("equal period bounds", "23514",
                        "UPDATE registration_periods SET end_at = start_at WHERE term_name = ?", "Example Set"),
                invalid("reversed period bounds", "23514", """
                        UPDATE registration_periods SET end_at = start_at - INTERVAL '1 day' WHERE term_name = ?
                        """, "Example Set"),
                invalid("missing required full name", "23502", """
                        INSERT INTO users (username, password_hash, role)
                        SELECT ?, password_hash, role FROM users WHERE username = 'seed_s1'
                        """, "missing_name")
        );
    }

    private static Arguments invalid(String name, String sqlState, String sql, Object... parameters) {
        return Arguments.of(name, sqlState, sql, parameters);
    }
}
