package io.contentionguard.verifier;

import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static java.nio.charset.StandardCharsets.UTF_8;

final class Database {
    private Database() {}

    static Map<String, String> settings() {
        var env = System.getenv();
        return Map.of("DB_HOST", env.getOrDefault("DB_HOST", "127.0.0.1"),
                "DB_PORT", env.getOrDefault("DB_PORT", "5432"),
                "DB_NAME", env.getOrDefault("DB_NAME", "contentionguard"),
                "DB_USER", env.getOrDefault("DB_USER", "contentionguard"),
                "DB_PASSWORD", Objects.requireNonNull(env.get("DB_PASSWORD"), "DB_PASSWORD"));
    }

    static Connection open() throws SQLException {
        var settings = settings();
        var source = new PGSimpleDataSource();
        source.setServerNames(new String[]{settings.get("DB_HOST")});
        source.setPortNumbers(new int[]{Integer.parseInt(settings.get("DB_PORT"))});
        source.setDatabaseName(settings.get("DB_NAME"));
        source.setUser(settings.get("DB_USER"));
        source.setPassword(settings.get("DB_PASSWORD"));
        source.setApplicationName("contentionguard-phase5");
        source.setConnectTimeout(3);
        source.setSocketTimeout(12);
        return source.getConnection();
    }

    static String identifier(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    static String sql(String path) {
        try (var input = Objects.requireNonNull(Database.class.getResourceAsStream("/database/" + path), path)) {
            return new String(input.readAllBytes(), UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static void execute(Connection db, String sql) throws SQLException {
        try (var stmt = db.createStatement()) {
            stmt.execute(sql);
        }
    }

    @FunctionalInterface
    interface Row<T> {
        T read(ResultSet row) throws SQLException;
    }

    static <T> List<T> list(Connection db, String sql, Row<T> read, Object... args) throws SQLException {
        try (var stmt = db.prepareStatement(sql)) {
            bind(stmt, args);
            try (var result = stmt.executeQuery()) {
                var rows = new ArrayList<T>();
                while (result.next()) rows.add(read.read(result));
                return rows;
            }
        }
    }

    static <T> T one(Connection db, String sql, Row<T> read, Object... args) throws SQLException {
        return list(db, sql, read, args).getFirst();
    }

    static int update(Connection db, String sql, Object... args) throws SQLException {
        try (var stmt = db.prepareStatement(sql)) {
            bind(stmt, args);
            return stmt.executeUpdate();
        }
    }

    private static void bind(PreparedStatement stmt, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
    }
}
