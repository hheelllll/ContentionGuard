package io.contentionguard.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.contentionguard.common.HealthResponse;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ClientMain {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> COMMANDS = Set.of("health", "ready");

    private ClientMain() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv().getOrDefault("CLIENT_BASE_URL", "http://127.0.0.1:8080"),
                System.out, System.err));
    }

    static int run(String[] args, String base, PrintStream out, PrintStream err) {
        if (args.length == 0 || (args.length == 1 && args[0].equals("help"))) {
            out.println("Usage: client shell | health | ready | help");
            return 0;
        }
        if (args.length == 1 && args[0].equals("shell")) {
            return ClientShell.run(base, out, err);
        }
        if (args.length != 1 || !COMMANDS.contains(args[0])) {
            err.println("Unknown command. Use shell, health, ready or help.");
            return 2;
        }
        String command = args[0];
        try {
            URI endpoint = baseUri(base).resolve(command);
            try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
                var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(7))
                        .header("Accept", "application/json").GET().build();
                var response = readResponse(http, request);
                String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
                if (!type.equalsIgnoreCase("application/json")) {
                    err.println("Invalid response: expected JSON.");
                    return 1;
                }
                var probe = JSON.readValue(response.body(), HealthResponse.class);
                String status = probe == null ? null : probe.status();
                String expected = command.equals("health") ? "UP" : "READY";
                if (response.statusCode() == 200 && expected.equals(status)) {
                    out.println(command + ": " + status);
                    return 0;
                }
                if (command.equals("ready") && response.statusCode() == 503 && "UNAVAILABLE".equals(status)) {
                    err.println("ready: UNAVAILABLE (HTTP 503)");
                } else {
                    err.println("Unexpected probe response (HTTP " + response.statusCode() + ").");
                }
            }
        } catch (IllegalArgumentException invalid) {
            err.println("Invalid CLIENT_BASE_URL. Supply an HTTP or HTTPS base URL.");
            return 2;
        } catch (JsonProcessingException malformed) {
            err.println("Invalid JSON probe response.");
        } catch (HttpTimeoutException timeout) {
            err.println("Server request timed out.");
        } catch (IOException unavailable) {
            err.println("Cannot communicate with server.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            err.println("Request interrupted.");
        }
        return 1;
    }

    static URI baseUri(String base) {
        URI uri = URI.create(base);
        if (uri.getScheme() == null || uri.getHost() == null || !Set.of("http", "https").contains(uri.getScheme().toLowerCase(Locale.ROOT))
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException();
        }
        return base.endsWith("/") ? uri : URI.create(base + "/");
    }

    static HttpResponse<String> readResponse(HttpClient http, HttpRequest request)
            throws IOException, InterruptedException {
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            // On JDK 21 the request timeout alone can expire before headers, but not during a stalled body.
            return pending.get(request.timeout().orElseThrow().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException expired) {
            throw new HttpTimeoutException("Response body deadline exceeded");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException networkError) {
                throw networkError;
            }
            throw new IOException("HTTP request failed", failed.getCause());
        } finally {
            pending.cancel(true);
        }
    }
}
