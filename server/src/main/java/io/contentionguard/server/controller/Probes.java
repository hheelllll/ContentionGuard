package io.contentionguard.server.controller;

import io.contentionguard.common.ErrorResponse;
import io.contentionguard.common.HealthResponse;
import io.javalin.Javalin;

import javax.sql.DataSource;
import java.sql.SQLException;

public final class Probes {
    private Probes() {
    }

    public static void register(Javalin app, DataSource database) {
        app.get("/health", ctx -> ctx.json(new HealthResponse("UP")));
        app.get("/ready", ctx -> {
            boolean ready = canQuery(database);
            ctx.status(ready ? 200 : 503).json(new HealthResponse(ready ? "READY" : "UNAVAILABLE"));
        });
        app.error(400, ctx -> ctx.json(new ErrorResponse(ctx.path().startsWith("/api/") ? "INVALID_REQUEST" : "Bad request")));
        app.error(404, ctx -> ctx.json(new ErrorResponse(ctx.path().startsWith("/api/") ? "NOT_FOUND" : "Route not found")));
        app.error(405, ctx -> ctx.json(new ErrorResponse("Method not allowed")));
        app.exception(Exception.class, (failure, ctx) -> {
            org.slf4j.LoggerFactory.getLogger(Probes.class).warn("Request failed ({})", failure.getClass().getSimpleName());
            ctx.status(500).json(new ErrorResponse("INTERNAL_ERROR"));
        });
    }

    private static boolean canQuery(DataSource database) {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement("SELECT 1")) {
            statement.setQueryTimeout(2);
            try (var result = statement.executeQuery()) {
                return result.next() && result.getInt(1) == 1;
            }
        } catch (SQLException unavailable) {
            return false;
        }
    }
}
