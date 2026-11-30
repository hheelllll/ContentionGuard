package io.contentionguard.it;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class InfrastructureIT {
    private final String base = System.getenv().getOrDefault("CLIENT_BASE_URL", "http://127.0.0.1:8080")
            .replaceAll("/+$", "");

    @Test
    void livenessOverHttp() throws Exception {
        assertJson("/health", 200, "status", "UP");
    }

    @Test
    void unknownRouteHasPublicError() throws Exception {
        assertJson("/missing", 404, "error", "Route not found");
    }

    @Test
    void databaseIsReadyOverJdbc() throws Exception {
        assertJson("/ready", 200, "status", "READY");
    }

    @Test
    void separateClientJvmReadsLiveness() throws Exception {
        assertClient("health", "UP");
    }

    @Test
    void separateClientJvmReadsReadiness() throws Exception {
        assertClient("ready", "READY");
    }

    private void assertJson(String route, int code, String field, String value) throws Exception {
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            var request = HttpRequest.newBuilder(URI.create(base + route)).timeout(Duration.ofSeconds(7)).GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(code, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
            var body = new ObjectMapper().readTree(response.body());
            assertEquals(1, body.size());
            assertEquals(value, body.path(field).asText());
        }
    }

    private void assertClient(String command, String expected) throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var builder = new ProcessBuilder(java, "-jar", System.getProperty("client.jar"), command)
                .redirectErrorStream(true);
        builder.environment().keySet().removeIf(key -> key.startsWith("DB_") || key.equalsIgnoreCase("PGPASSWORD"));
        builder.environment().put("CLIENT_BASE_URL", base);
        var client = builder.start();
        try {
            assertTrue(client.waitFor(12, TimeUnit.SECONDS), "Client exceeded 12 seconds");
            assertEquals(0, client.exitValue());
            assertEquals(command + ": " + expected,
                    new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim());
        } finally {
            if (client.isAlive()) client.destroyForcibly();
        }
    }
}
