package io.contentionguard.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class Phase2Server implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();

    record Reply(int status, JsonNode body) {
        JsonNode expect(int expected) {
            assertEquals(expected, status, body::toString);
            return body;
        }

        void error(int expected, String code) {
            assertEquals(JSON.createObjectNode().put("error", code), expect(expected));
        }
    }

    private final Path control;
    private final String schema = "phase2_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private Connection db;
    private boolean initialized;
    private Process server;
    private URI base;

    Phase2Server(Path control) {
        this.control = control;
    }

    void start() throws Exception {
        start("demo");
    }

    void start(String seed) throws Exception {
        db = Phase1Database.connect();
        Phase1Database.initialize(db, schema, seed, LocalDate.now(ZoneId.of("Asia/Shanghai")));
        db.commit();
        initialized = true;
        db.setAutoCommit(true);
        db.setSchema(schema);

        int port;
        try (var socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        base = URI.create("http://127.0.0.1:" + port);
        var builder = new ProcessBuilder(JAVA, "-jar", System.getProperty("server.jar"), "--control-dir", control.toString())
                .redirectErrorStream(true).redirectOutput(control.resolve("server.log").toFile());
        builder.environment().put("DB_SCHEMA", schema);
        builder.environment().put("DB_POOL_MAX_SIZE", "4");
        builder.environment().put("SERVER_HOST", "127.0.0.1");
        builder.environment().put("SERVER_PORT", Integer.toString(port));
        server = builder.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(control.resolve("started"))) {
            assertTrue(server.isAlive() && System.nanoTime() < deadline,
                    () -> "Server failed to bind. See " + control.resolve("server.log"));
            Thread.sleep(25);
        }
    }

    String login(String username, String password) throws Exception {
        return call("POST", "/api/auth/login", null, Map.of("username", username, "password", password))
                .expect(200).path("token").asText();
    }

    Reply call(String method, String path, String token, Object body) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(6));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body().isEmpty()
                ? MissingNode.getInstance() : JSON.readTree(response.body()));
    }

    long apply(String student, String course) throws Exception {
        var body = call("POST", "/api/applications", student, Map.of("courseId", course)).expect(201);
        assertEquals("Pending", body.path("status").asText());
        return body.path("applicationId").longValue();
    }

    Reply decide(String admin, long id, String decision) throws Exception {
        return call("POST", "/api/admin/applications/" + id + "/decision", admin, Map.of("decision", decision));
    }

    Reply drop(String student, long id) throws Exception {
        return call("POST", "/api/applications/" + id + "/drop", student, null);
    }

    String applicationState(long id) throws Exception {
        return scalar("SELECT ROW(status, decided_at, decided_by)::text FROM course_applications WHERE application_id = ?", id);
    }

    long applicationId(String username, String course) throws Exception {
        return Long.parseLong(scalar("""
                SELECT a.application_id FROM course_applications a JOIN users u ON u.user_id = a.student_id
                WHERE u.username = ? AND a.course_id = ?
                """, username, course));
    }

    String scalar(String sql, Object... values) throws Exception {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next(), sql);
                return rows.getString(1);
            }
        }
    }

    int update(String sql, Object... values) throws Exception {
        return Phase1Database.update(db, sql, values);
    }

    Connection independentConnection() throws Exception {
        var connection = Phase1Database.connect();
        try {
            connection.setSchema(schema);
            return connection;
        } catch (Exception failure) {
            connection.close();
            throw failure;
        }
    }

    ProcessBuilder client() {
        var builder = new ProcessBuilder(JAVA, "-jar", System.getProperty("client.jar"), "shell")
                .redirectErrorStream(true);
        builder.environment().keySet().removeIf(key -> key.startsWith("DB_") || key.startsWith("PG"));
        builder.environment().put("CLIENT_BASE_URL", base.toString());
        return builder;
    }

    String cli(String name, String input, int exitCode) throws Exception {
        var output = control.resolve(name + ".log");
        var process = client().redirectOutput(output.toFile()).start();
        try {
            try (var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "CLI timed out");
            String text = Files.readString(output);
            assertEquals(exitCode, process.exitValue(), text);
            return text;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    @Override
    public void close() throws Exception {
        try (var connection = db) {
            http.close();
            try {
                if (server != null && server.isAlive()) {
                    Files.createFile(control.resolve("stop"));
                    assertTrue(server.waitFor(10, TimeUnit.SECONDS), "Test Server did not stop");
                    assertEquals(0, server.exitValue());
                }
            } finally {
                if (server != null && server.isAlive()) {
                    server.destroyForcibly();
                    server.waitFor(5, TimeUnit.SECONDS);
                }
                if (initialized) {
                    try (var statement = connection.createStatement()) {
                        statement.execute("DROP SCHEMA " + schema + " CASCADE");
                    }
                }
            }
        }
    }
}
