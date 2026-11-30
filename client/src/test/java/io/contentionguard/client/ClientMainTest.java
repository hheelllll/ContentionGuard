package io.contentionguard.client;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ClientMainTest {
    private final ByteArrayOutputStream messages = new ByteArrayOutputStream();
    private final PrintStream output = new PrintStream(messages, true, StandardCharsets.UTF_8);

    @ParameterizedTest
    @ValueSource(strings = {"jdbc:postgresql:test", "//localhost", "http://u:p@localhost", "http://localhost:65536"})
    void rejectsInvalidBaseWithoutEchoingIt(String base) {
        assertEquals(2, ClientMain.run(new String[]{"health"}, base, output, output));
        assertFalse(messages.toString().contains(base));
    }

    @Test
    void handlesHelpAndUnknownCommandsLocally() {
        assertEquals(0, ClientMain.run(new String[]{"help"}, "", output, output));
        assertEquals(2, ClientMain.run(new String[]{"invalid"}, "", output, output));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "health|200|application/json|{\"status\":\"UP\"}|0",
            "ready|200|application/json|{\"status\":\"READY\"}|0",
            "ready|503|application/json|{\"status\":\"UNAVAILABLE\"}|1",
            "ready|200|application/json|{\"status\":\"UP\"}|1",
            "health|200|text/html|untrusted-content|1",
            "health|200|application/json|untrusted-content|1",
            "health|200|application/json|{\"status\":\"UP\"} null|1",
            "health|200|application/json|null|1"
    })
    void checksWireResponse(String command, int code, String type, String body, int expected) throws Exception {
        var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/api/" + command, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(code, bytes.length);
            try (var stream = exchange.getResponseBody()) {
                stream.write(bytes);
            }
        });
        stub.start();
        try {
            assertEquals(expected, ClientMain.run(new String[]{command},
                    "http://127.0.0.1:" + stub.getAddress().getPort() + "/api", output, output));
            assertFalse(messages.toString().contains("untrusted-content"));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void timesOutWhenHeadersArriveButTheBodyStalls() throws Exception {
        var release = new CountDownLatch(1);
        var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/health", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 128);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                release.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        stub.start();
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + stub.getAddress().getPort() + "/health"))
                    .timeout(Duration.ofSeconds(1)).GET().build();
            assertThrows(HttpTimeoutException.class, () -> ClientMain.readResponse(http, request));
        } finally {
            release.countDown();
            stub.stop(0);
        }
    }
}
