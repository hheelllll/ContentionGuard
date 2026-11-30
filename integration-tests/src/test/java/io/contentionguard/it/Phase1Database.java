package io.contentionguard.it;

import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;

final class Phase1Database {
    private Phase1Database() {
    }

    static Connection connect() throws SQLException {
        var env = System.getenv();
        var source = new PGSimpleDataSource();
        source.setServerNames(new String[]{env.get("DB_HOST")});
        source.setPortNumbers(new int[]{Integer.parseInt(env.get("DB_PORT"))});
        source.setDatabaseName(env.get("DB_NAME"));
        source.setUser(env.get("DB_USER"));
        source.setPassword(env.get("DB_PASSWORD"));
        source.setConnectTimeout(3);
        return source.getConnection();
    }

    static void initialize(Connection db, String seed) throws SQLException, IOException {
        // Closing the connection rolls back the fixture, including its schema and sequences.
        String schema = "phase1_" + UUID.randomUUID().toString().replace("-", "");
        initialize(db, schema, seed, LocalDate.of(2026, 11, 26));
    }

    static void initialize(Connection db, String schema, String seed, LocalDate baseDate)
            throws SQLException, IOException {
        db.setAutoCommit(false);
        try (var statement = db.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("SET LOCAL search_path TO " + schema + ", pg_catalog");
            statement.execute(sql("schema/001_schema.sql"));
            String fixture = sql("seeds/seed_" + seed + ".sql").replace(":'base_date'", "'" + baseDate + "'");
            statement.execute(fixture);
        }
    }

    static String sql(String file) throws IOException {
        return Files.readString(Path.of(System.getProperty("database.dir"), file));
    }

    static int update(Connection db, String sql, Object... parameters) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            return statement.executeUpdate();
        }
    }
}
