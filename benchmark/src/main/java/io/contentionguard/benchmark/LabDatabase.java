package io.contentionguard.benchmark;

import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static java.nio.charset.StandardCharsets.UTF_8;

final class LabDatabase {
    private LabDatabase() {
    }

    static Connection connect() throws SQLException {
        return source("contentionguard-phase4").getConnection();
    }

    static PGSimpleDataSource source(String application) {
        var env = System.getenv();
        var source = new PGSimpleDataSource();
        source.setServerNames(new String[]{env.getOrDefault("DB_HOST", "127.0.0.1")});
        source.setPortNumbers(new int[]{Integer.parseInt(env.getOrDefault("DB_PORT", "5432"))});
        source.setDatabaseName(env.getOrDefault("DB_NAME", "contentionguard"));
        source.setUser(env.getOrDefault("DB_USER", "contentionguard"));
        source.setPassword(Objects.requireNonNull(env.get("DB_PASSWORD"), "DB_PASSWORD"));
        source.setApplicationName(application);
        source.setPrepareThreshold(0);
        source.setConnectTimeout(5);
        source.setSocketTimeout(120);
        return source;
    }

    static String sql(String file) throws IOException {
        try (var input = Objects.requireNonNull(LabDatabase.class.getResourceAsStream("/database/" + file), file)) {
            return new String(input.readAllBytes(), UTF_8);
        }
    }

    static void execute(Connection db, String sql) throws SQLException {
        try (var statement = db.createStatement()) {
            statement.execute(sql);
        }
    }

    @FunctionalInterface
    interface Row<T> {
        T read(ResultSet row) throws SQLException;
    }

    static <T> List<T> list(Connection db, String sql, Row<T> read, Object... args) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (var rows = statement.executeQuery()) {
                var result = new ArrayList<T>();
                while (rows.next()) {
                    result.add(read.read(rows));
                }
                return result;
            }
        }
    }
}
