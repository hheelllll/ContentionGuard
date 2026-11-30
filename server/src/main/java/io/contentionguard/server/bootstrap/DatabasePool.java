package io.contentionguard.server.bootstrap;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.contentionguard.server.config.ServerConfig;
import org.postgresql.ds.PGSimpleDataSource;

final class DatabasePool {
    private DatabasePool() {
    }

    static HikariDataSource open(ServerConfig config) {
        var postgres = new PGSimpleDataSource();
        postgres.setServerNames(new String[]{config.dbHost()});
        postgres.setPortNumbers(new int[]{config.dbPort()});
        postgres.setDatabaseName(config.dbName());
        postgres.setCurrentSchema(System.getenv().getOrDefault("DB_SCHEMA", "public"));
        postgres.setUser(config.dbUser());
        postgres.setPassword(config.dbPassword());
        postgres.setConnectTimeout(2);
        postgres.setSocketTimeout(3);

        var pool = new HikariConfig();
        pool.setDataSource(postgres);
        pool.setPoolName("ContentionGuard");
        pool.setMaximumPoolSize(config.poolSize());
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(2500);
        pool.setValidationTimeout(1000);
        // Keep liveness available during a database outage. Readiness borrows on demand.
        pool.setInitializationFailTimeout(-1);
        return new HikariDataSource(pool);
    }
}
