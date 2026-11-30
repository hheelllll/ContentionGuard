package io.contentionguard.verifier;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.contentionguard.common.ApiDtos.Application;
import io.contentionguard.common.ApiDtos.ApplicationRequest;
import io.contentionguard.common.ApiDtos.CreatedApplication;
import io.contentionguard.common.ApiDtos.Credentials;
import io.contentionguard.common.ApiDtos.Decision;
import io.contentionguard.common.ApiDtos.DecisionRequest;
import io.contentionguard.common.ApiDtos.Status;
import io.contentionguard.verifier.HistoryVerifier.ApplicationRow;
import io.contentionguard.verifier.HistoryVerifier.Operation;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static io.contentionguard.verifier.HistoryVerifier.Action.*;
import static io.contentionguard.verifier.HistoryVerifier.Outcome.*;

final class HttpAdversary {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DUP_STUDENT = 2, TIMETABLE_STUDENT = 24, CREDIT_STUDENT = 25;
    private static final int POOL_SIZE = 24;

    enum Group {
        CAPACITY(20, 2, "COURSE_FULL"),
        TIMETABLE(5, 1, "TIME_CONFLICT"),
        CREDITS(5, 1, "CREDIT_LIMIT_EXCEEDED"),
        DUPLICATE(10, 1, "DUPLICATE_APPLICATION");

        final int sent, successes;
        final String rejection;

        Group(int sent, int successes, String rejection) {
            this.sent = sent;
            this.successes = successes;
            this.rejection = rejection;
        }
    }

    private record Request(String id, Group group, Long applicationId, long student, String course) {
        boolean apply() { return group == Group.DUPLICATE; }
        String path() { return apply() ? "/api/applications" : "/api/admin/applications/" + applicationId + "/decision"; }
    }

    record Exchange(Group group, String path, int status, String body, Operation operation) {}

    record GroupResult(Group group, int sent, long committed, long rejected, long observedValue, boolean matched) {}

    record Run(String schema, long serverPid, int port, List<Exchange> exchanges, List<GroupResult> groups,
               InvariantReport snapshot, HistoryVerifier.Report history, long http500, long explicitDeadlocks,
               long databaseDeadlockDelta, boolean matched) {}

    private HttpAdversary() {}

    static Run run(Path jar, Path out, boolean keepData) throws Exception {
        try (var fixture = new Fixture("http", keepData)) {
            var requests = seed(fixture);
            var initial = HistoryVerifier.snapshot(fixture.connection, fixture.schema);
            if (!InvariantChecker.check(fixture.connection, fixture.schema).isPassed()) {
                throw new IllegalStateException("Invalid A5 initial fixture");
            }
            long deadlocksBefore = deadlocks(fixture.connection);
            Path control = Files.createDirectory(out.resolve("server"));
            var log = control.resolve("server.log");
            List<Exchange> exchanges;
            long pid;
            int port;
            try (var server = new ChildServer(jar, fixture.schema, control);
                 var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                         .version(HttpClient.Version.HTTP_1_1).build()) {
                server.awaitStart();
                pid = server.process.pid();
                port = server.port;
                var ready = client.send(HttpRequest.newBuilder(server.uri.resolve("/ready"))
                        .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (ready.statusCode() != 200 || !"READY".equals(JSON.readTree(ready.body()).path("status").asText())) {
                    throw new IllegalStateException("A5 Server did not pass /ready: " + ready.statusCode());
                }
                String admin = login(client, server.uri, Fixture.ADMIN);
                String student = login(client, server.uri, DUP_STUDENT);
                List<Callable<Exchange>> operations = requests.stream().<Callable<Exchange>>map(request ->
                        () -> exchange(client, server.uri, request, request.apply() ? student : admin)).toList();
                exchanges = List.copyOf(Burst.run(operations));
            }
            long logDeadlocks;
            try (var lines = Files.lines(log)) {
                logDeadlocks = lines.filter(line -> line.contains("Database request failed (SQLSTATE 40P01)")).count();
            }
            long deadlockDelta = deadlocks(fixture.connection) - deadlocksBefore;
            long http500 = exchanges.stream().filter(exchange -> exchange.status() == 500).count();
            var finalRows = HistoryVerifier.snapshot(fixture.connection, fixture.schema);
            var history = HistoryVerifier.verify(initial, finalRows, exchanges.stream().map(Exchange::operation).toList());
            var snapshot = InvariantChecker.check(fixture.connection, fixture.schema);
            var groups = new ArrayList<GroupResult>();
            for (var group : Group.values()) groups.add(summarize(group, exchanges, fixture.connection));
            boolean matched = snapshot.isPassed() && history.isPassed()
                    && history.i5History() == HistoryVerifier.Verdict.NOT_VERIFIABLE
                    && history.i6History() == HistoryVerifier.Verdict.NOT_VERIFIABLE
                    && http500 == 0 && logDeadlocks == 0 && deadlockDelta == 0
                    && groups.stream().allMatch(GroupResult::matched);
            return new Run(fixture.schema, pid, port, exchanges, List.copyOf(groups), snapshot, history,
                    http500, logDeadlocks, deadlockDelta, matched);
        }
    }

    private static List<Request> seed(Fixture fixture) throws SQLException {
        fixture.usersAndWindow(25);
        fixture.course("C_CAP", 1, "09:00", "10:30", 3, 3);
        fixture.confirmed(23, "C_CAP");
        fixture.fifteenCredits(CREDIT_STUDENT);
        fixture.course("C_DUP", 2, "13:00", "14:00", 3, 30);
        var work = new ArrayList<Request>();
        for (int i = 0; i < Group.CAPACITY.sent; i++) {
            work.add(approval(Group.CAPACITY, i, fixture.pending(i + 3, "C_CAP")));
        }
        for (int i = 0; i < Group.TIMETABLE.sent; i++) {
            String course = "C_OVERLAP" + i;
            fixture.course(course, 1, "09:00", "10:30", 3, 30);
            work.add(approval(Group.TIMETABLE, i, fixture.pending(TIMETABLE_STUDENT, course)));
        }
        for (int i = 0; i < Group.CREDITS.sent; i++) {
            String course = "C_CREDIT" + i;
            fixture.course(course, i + 2, "10:00", "11:00", 3, 30);
            work.add(approval(Group.CREDITS, i, fixture.pending(CREDIT_STUDENT, course)));
        }
        for (int i = 0; i < Group.DUPLICATE.sent; i++) {
            work.add(new Request("DUPLICATE-" + (i + 1), Group.DUPLICATE, null, DUP_STUDENT, "C_DUP"));
        }
        return work;
    }

    private static Request approval(Group group, int number, Fixture.Target target) {
        return new Request(group.name() + "-" + (number + 1), group, target.applicationId(), target.studentId(), target.courseId());
    }

    private static String login(HttpClient client, URI base, long id) throws Exception {
        var reply = post(client, base, "/api/auth/login", null, new Credentials("verifier_" + id, Fixture.PASSWORD));
        if (reply.statusCode() != 200) throw new IllegalStateException("Fixture login failed: HTTP " + reply.statusCode());
        return JSON.readTree(reply.body()).required("token").asText();
    }

    private static Exchange exchange(HttpClient client, URI uri, Request request, String token) throws InterruptedException {
        var outcome = ERROR;
        String error = "";
        int status = 0;
        String body = "";
        Long id = request.applicationId();
        ApplicationRow after = null;
        long started = System.nanoTime();
        try {
            var reply = post(client, uri, request.path(), token, request.apply()
                    ? new ApplicationRequest(request.course()) : new DecisionRequest(Decision.APPROVE));
            status = reply.statusCode();
            body = reply.body();
            if (request.apply() && status == 201) {
                var app = JSON.readValue(body, CreatedApplication.class);
                id = app.applicationId();
                after = new ApplicationRow(id, request.student(), request.course(), app.status(),
                        OffsetDateTime.parse(app.createdAt()).toInstant(), null, null);
                outcome = COMMITTED;
            } else if (!request.apply() && status == 200) {
                var app = JSON.readValue(body, Application.class);
                after = new ApplicationRow(app.applicationId(), app.studentId(), app.courseId(), app.status(),
                        OffsetDateTime.parse(app.createdAt()).toInstant(), OffsetDateTime.parse(app.decidedAt()).toInstant(),
                        app.decidedBy());
                outcome = COMMITTED;
            } else {
                error = JSON.readTree(body).path("error").asText();
                if (status == 409) outcome = BUSINESS_REJECTED;
            }
        } catch (IOException | java.time.DateTimeException failure) {
            error = failure.getClass().getSimpleName();
        }
        var operation = new Operation(request.id(), request.apply() ? APPLY : APPROVE, id, request.student(), request.course(),
                outcome, error, System.nanoTime() - started, "HTTP", null, null, after);
        return new Exchange(request.group(), request.path(), status, body, operation);
    }

    private static HttpResponse<String> post(HttpClient client, URI base, String path, String token, Object payload)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static GroupResult summarize(Group group, List<Exchange> exchanges, Connection db) throws SQLException {
        var within = exchanges.stream().filter(e -> e.group() == group).toList();
        long committed = within.stream().filter(e -> e.operation().outcome() == COMMITTED).count();
        long rejected = within.stream().filter(e -> e.status() == 409 && e.operation().outcome() == BUSINESS_REJECTED
                && group.rejection.equals(e.operation().errorOrSqlState())).count();
        long metric = switch (group) {
            case CAPACITY -> AdversarialSuite.confirmed(db, "C_CAP");
            case TIMETABLE -> Database.one(db, "SELECT count(*) FROM course_applications WHERE student_id = ? AND status = 'Confirmed'",
                    row -> row.getLong(1), TIMETABLE_STUDENT);
            case CREDITS -> AdversarialSuite.credits(db, CREDIT_STUDENT, 1);
            case DUPLICATE -> Database.one(db, """
                    SELECT count(*) FROM course_applications WHERE student_id = ? AND course_id = 'C_DUP'
                    AND status IN ('Pending', 'Confirmed')
                    """, row -> row.getLong(1), DUP_STUDENT);
        };
        long expected = switch (group) {
            case CAPACITY -> 3;
            case TIMETABLE, DUPLICATE -> 1;
            case CREDITS -> 18;
        };
        boolean decisions = within.stream().filter(e -> e.operation().outcome() == COMMITTED)
                .allMatch(e -> group == Group.DUPLICATE ? e.operation().after().status() == Status.Pending
                        : Long.valueOf(Fixture.ADMIN).equals(e.operation().after().decidedBy()));
        return new GroupResult(group, within.size(), committed, rejected, metric, within.size() == group.sent
                && committed == group.successes && rejected == group.sent - group.successes && metric == expected && decisions);
    }

    private static long deadlocks(Connection db) throws SQLException {
        return Database.one(db, "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()",
                row -> row.getLong(1));
    }

    private static final class ChildServer implements AutoCloseable {
        private final Process process;
        private final Path control;
        private final int port;
        private final URI uri;

        ChildServer(Path jar, String schema, Path control) throws IOException {
            this.control = control;
            try (var socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
                port = socket.getLocalPort();
            }
            uri = URI.create("http://127.0.0.1:" + port);
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            var builder = new ProcessBuilder(java, "-jar", jar.toAbsolutePath().toString(),
                    "--control-dir", control.toAbsolutePath().toString()).redirectErrorStream(true)
                    .redirectOutput(control.resolve("server.log").toFile());
            builder.environment().putAll(Database.settings());
            builder.environment().put("DB_SCHEMA", schema);
            builder.environment().put("DB_POOL_MAX_SIZE", Integer.toString(POOL_SIZE));
            builder.environment().put("SERVER_HOST", "127.0.0.1");
            builder.environment().put("SERVER_PORT", Integer.toString(port));
            process = builder.start();
        }

        void awaitStart() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (!Files.exists(control.resolve("started"))) {
                if (!process.isAlive() || System.nanoTime() >= deadline) {
                    throw new IllegalStateException("A5 Server failed to start. See " + control.resolve("server.log"));
                }
                Thread.sleep(25);
            }
        }

        @Override
        public void close() throws IOException, InterruptedException {
            try {
                if (process.isAlive()) {
                    Files.createFile(control.resolve("stop"));
                    if (!process.waitFor(12, TimeUnit.SECONDS)) throw new IllegalStateException("A5 Server shutdown timed out");
                }
                if (process.exitValue() != 0) throw new IllegalStateException("A5 Server exited " + process.exitValue());
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }
}
