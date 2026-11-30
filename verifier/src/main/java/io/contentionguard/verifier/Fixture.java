package io.contentionguard.verifier;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

public final class Fixture implements AutoCloseable {
    public static final long ADMIN = 1;
    static final String PASSWORD = "phase5-fixture-only";
    static final String CREATE_APPLICATION = Database.sql("queries/create_application.sql");
    private static final String PASSWORD_HASH = fixtureHash();

    public record Target(long applicationId, long studentId, String courseId) {}

    final String schema;
    final Connection connection;
    private final boolean keepData;

    Fixture(String purpose, boolean keepData) throws SQLException {
        this("cg_phase5_", purpose, keepData);
    }

    public static Fixture forPhase6(String purpose) throws SQLException {
        return new Fixture("cg_phase6_", purpose, false);
    }

    public static Fixture forPhase7(String purpose) throws SQLException {
        return new Fixture("cg_phase7_", purpose, false);
    }

    private Fixture(String prefix, String purpose, boolean keepData) throws SQLException {
        schema = prefix + purpose + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        this.keepData = keepData;
        connection = Database.open();
        try {
            connection.setAutoCommit(false);
            Database.execute(connection, "CREATE SCHEMA " + Database.identifier(schema));
            connection.setSchema(schema);
            Database.execute(connection, Database.sql("schema/001_schema.sql"));
            Database.execute(connection, Database.sql("indexes/create_group_a.sql"));
            connection.commit();
            connection.setAutoCommit(true);
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
    }

    Connection worker() throws SQLException {
        var worker = Database.open();
        try {
            worker.setSchema(schema);
            return worker;
        } catch (SQLException failure) {
            worker.close();
            throw failure;
        }
    }

    public String schema() { return schema; }

    public Connection connection() { return connection; }

    public void usersAndWindow(int lastUser) throws SQLException {
        Database.update(connection, """
                INSERT INTO users (user_id, username, password_hash, full_name, role)
                SELECT id, 'verifier_' || id, ?, 'Verifier ' || id,
                       CASE WHEN id = 1 THEN 'ADMIN' ELSE 'STUDENT' END
                FROM generate_series(1, ?) AS ids(id)
                """, PASSWORD_HASH, lastUser);
        Database.execute(connection, "SELECT setval(pg_get_serial_sequence('users','user_id'), (SELECT max(user_id) FROM users))");
        Database.execute(connection, """
                INSERT INTO registration_periods (term_name, start_at, end_at, is_active)
                VALUES ('Phase 5', now() - interval '1 day', now() + interval '1 day', true)
                """);
    }

    public void course(String id, int day, String start, String end, int credits, int capacity) throws SQLException {
        Database.update(connection, """
                INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time, location, credits, capacity)
                VALUES (?, 1, ?, ?, ?, ?, 'Verifier Lab', ?, ?)
                """, id, id, day, LocalTime.parse(start), LocalTime.parse(end), credits, capacity);
    }

    public Target pending(long student, String course) throws SQLException {
        var now = Database.one(connection, "SELECT clock_timestamp()", row -> row.getObject(1, OffsetDateTime.class));
        return new Target(Database.one(connection, CREATE_APPLICATION, row -> row.getLong(1), student, course, now),
                student, course);
    }

    public void confirmed(long student, String course) throws SQLException {
        Database.update(connection, """
                INSERT INTO course_applications (student_id, course_id, status, created_at, decided_at, decided_by)
                VALUES (?, ?, 'Confirmed', now() - interval '3 minutes', now() - interval '2 minutes', ?)
                """, student, course, ADMIN);
    }

    void fifteenCredits(long student) throws SQLException {
        course("C_BASE12", 1, "08:00", "09:00", 12, 30);
        course("C_BASE3", 1, "09:00", "10:00", 3, 30);
        confirmed(student, "C_BASE12");
        confirmed(student, "C_BASE3");
    }

    @Override
    public void close() throws SQLException {
        try (connection) {
            if (!keepData) Database.execute(connection, "DROP SCHEMA " + Database.identifier(schema) + " CASCADE");
        }
    }

    private static String fixtureHash() {
        var salt = HexFormat.of().parseHex("4479f896e15e27d27ac7e71d0092faef");
        var input = new PBEKeySpec(PASSWORD.toCharArray(), salt, 100_000, 256);
        try {
            var encoder = Base64.getEncoder();
            byte[] hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(input).getEncoded();
            return "pbkdf2-sha256$100000$" + encoder.encodeToString(salt) + "$" + encoder.encodeToString(hash);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Fixture uses the Java 21 PBKDF2 algorithm", failure);
        } finally {
            input.clearPassword();
        }
    }
}
