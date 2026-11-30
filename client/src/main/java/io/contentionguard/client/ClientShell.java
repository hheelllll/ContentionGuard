package io.contentionguard.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.contentionguard.common.ApiDtos.*;
import io.contentionguard.common.ErrorResponse;

import java.io.BufferedReader;
import java.io.Console;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class ClientShell {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String USAGE = """
            register [username]             login [username]       logout
            profile [tel]                   courses [periodId]     course <courseId>
            apply <courseId>                applications [status]  drop <applicationId>
            admin applications [courseId|*] [status]
            admin approve <applicationId>    admin reject <applicationId>
            admin add-course                admin update-course <courseId>
            admin delete-course <courseId>   admin statistics [courseIds...]
            help                            exit
            """;

    private final URI base;
    private final HttpClient http;
    private final PrintStream out;
    private final PrintStream err;
    private final Console console = System.console();
    private final BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    private String token;

    private ClientShell(URI base, HttpClient http, PrintStream out, PrintStream err) {
        this.base = base;
        this.http = http;
        this.out = out;
        this.err = err;
    }

    static int run(String base, PrintStream out, PrintStream err) {
        URI uri;
        try {
            uri = ClientMain.baseUri(base);
        } catch (IllegalArgumentException invalid) {
            err.println("Invalid CLIENT_BASE_URL. Supply an HTTP or HTTPS base URL.");
            return 2;
        }
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            return new ClientShell(uri, http, out, err).readCommands();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            err.println("Request interrupted.");
        } catch (IOException unavailable) {
            err.println("Cannot read commands.");
        }
        return 1;
    }

    private int readCommands() throws IOException, InterruptedException {
        boolean failed = false;
        out.println("ContentionGuard. Type help for commands.");
        readyForCommand();
        while (true) {
            String line = console == null ? input.readLine() : console.readLine("cg> ");
            if (line == null || line.strip().equals("exit")) {
                return failed ? 1 : 0;
            }
            if (line.isBlank()) {
                continue;
            }
            try {
                dispatch(line.strip().split("\\s+"));
            } catch (CommandFailure rejected) {
                err.println(rejected.getMessage());
                failed = true;
            } catch (NumberFormatException invalid) {
                err.println("Expected a numeric ID or course field.");
                failed = true;
            } catch (EOFException incomplete) {
                err.println("Input ended during a command.");
                return 1;
            } catch (HttpTimeoutException timeout) {
                err.println("Server request timed out.");
                failed = true;
            } catch (IOException unavailable) {
                err.println("Cannot complete the HTTP request or read its JSON response.");
                failed = true;
            }
            readyForCommand();
        }
    }

    private void readyForCommand() {
        if (console == null) {
            err.flush();
            out.println("[CLI-READY]");
            out.flush();
        }
    }

    private void dispatch(String[] args) throws IOException, InterruptedException {
        switch (args[0]) {
            case "help" -> out.print(USAGE);
            case "register" -> {
                String username = username(args);
                String name = prompt("Full name");
                var user = request("POST", "api/users/register",
                        new Registration(username, password(), name), 201, User.class);
                out.println("Registered " + user.username() + " (" + user.role() + ")");
            }
            case "login" -> {
                String username = username(args);
                token = null;
                var login = request("POST", "api/auth/login", new Credentials(username, password()), 200, Login.class);
                token = login.token();
                out.println("Logged in as " + login.user().username() + " (" + login.user().role() + ")");
            }
            case "logout" -> {
                token = null;
                out.println("Logged out.");
            }
            case "profile" -> {
                String tel = args.length == 1 ? prompt("Telephone (blank clears it)") : argument(args, 1, "profile [tel]");
                var user = request("PATCH", "api/me", new ProfileUpdate(tel.isBlank() ? null : tel), 200, User.class);
                out.println("Updated profile for " + user.username());
            }
            case "courses" -> {
                String path = "api/courses";
                if (args.length > 1) {
                    path += "?periodId=" + Integer.parseInt(argument(args, 1, "courses [periodId]"));
                }
                courses(List.of(request("GET", path, null, 200, Course[].class)));
            }
            case "course" -> courses(List.of(request("GET", "api/courses/" + segment(argument(args, 1, "course <courseId>")),
                    null, 200, Course.class)));
            case "apply" -> {
                var created = request("POST", "api/applications",
                        new ApplicationRequest(argument(args, 1, "apply <courseId>")), 201, CreatedApplication.class);
                out.println("A" + created.applicationId() + " " + created.status());
            }
            case "applications" -> applications("api/me/applications", null,
                    args.length > 1 ? status(argument(args, 1, "applications [status]")) : null);
            case "drop" -> applicationResult(request("POST",
                    "api/applications/" + applicationId(args, 1, "drop <applicationId>") + "/drop",
                    null, 200, Application.class));
            case "admin" -> admin(args);
            default -> throw new CommandFailure("Unknown command. Type help.");
        }
    }

    private void admin(String[] args) throws IOException, InterruptedException {
        if (args.length < 2) {
            throw new CommandFailure("Usage: admin <command>");
        }
        switch (args[1]) {
            case "applications" -> {
                if (args.length > 4) {
                    throw new CommandFailure("Usage: admin applications [courseId|*] [status]");
                }
                String course = args.length > 2 ? args[2] : null;
                String filter = args.length > 3 ? args[3] : null;
                if (filter == null && course != null && Set.of("pending", "confirmed", "rejected", "dropped", "all")
                        .contains(course.toLowerCase(Locale.ROOT))) {
                    filter = course;
                    course = null;
                }
                applications("api/admin/applications", "*".equals(course) ? null : course,
                        filter == null ? null : status(filter));
            }
            case "approve", "reject" -> {
                var decision = args[1].equals("approve") ? Decision.APPROVE : Decision.REJECT;
                long id = applicationId(args, 2, "admin " + args[1] + " <applicationId>");
                applicationResult(request("POST", "api/admin/applications/" + id + "/decision",
                        new DecisionRequest(decision), 200, Application.class));
            }
            case "add-course" -> courses(List.of(request("POST", "api/admin/courses", newCourse(), 201, Course.class)));
            case "update-course" -> {
                String course = argument(args, 2, "admin update-course <courseId>");
                courses(List.of(request("PATCH", "api/admin/courses/" + segment(course), coursePatch(), 200, Course.class)));
            }
            case "delete-course" -> {
                String course = argument(args, 2, "admin delete-course <courseId>");
                request("DELETE", "api/admin/courses/" + segment(course), null, 204, Void.class);
                out.println("Deleted " + course);
            }
            case "statistics" -> {
                var filters = new ArrayList<String>();
                for (int i = 2; i < args.length; i++) {
                    for (String id : args[i].split(",")) {
                        filters.add("courseId=" + encode(id));
                    }
                }
                var rows = request("GET", query("api/admin/enrollment-statistics", filters), null, 200, Enrollment[].class);
                table(new String[]{"Course ID", "Title", "Confirmed / Capacity", "Pending"}, Arrays.stream(rows)
                        .map(row -> new String[]{row.courseId(), row.title(), row.confirmedCount() + "/" + row.capacity(),
                                Long.toString(row.pendingCount())}).toList());
            }
            default -> throw new CommandFailure("Unknown administrator command. Type help.");
        }
    }

    private CourseRequest newCourse() throws IOException {
        return new CourseRequest(prompt("Course ID"), Integer.parseInt(prompt("Period ID")), prompt("Title"),
                Integer.parseInt(prompt("Day (1=Mon, 7=Sun)")), prompt("Start time (HH:mm)"), prompt("End time (HH:mm)"),
                prompt("Location"), Integer.parseInt(prompt("Credits")), Integer.parseInt(prompt("Capacity")));
    }

    private ObjectNode coursePatch() throws IOException {
        out.println("Leave fields blank to retain their values.");
        var changes = JSON.createObjectNode();
        for (String field : List.of("title", "dayOfWeek", "startTime", "endTime", "location", "credits", "capacity")) {
            String value = prompt(field);
            if (!value.isBlank()) {
                switch (field) {
                    case "dayOfWeek", "credits", "capacity" -> changes.put(field, Integer.parseInt(value));
                    default -> changes.put(field, value);
                }
            }
        }
        return changes;
    }

    private void applications(String path, String course, Status status) throws IOException, InterruptedException {
        var filters = new ArrayList<String>();
        if (course != null) {
            filters.add("courseId=" + encode(course));
        }
        if (status != null) {
            filters.add("status=" + status.name());
        }
        var rows = request("GET", query(path, filters), null, 200, Application[].class);
        table(new String[]{"Application ID", "Course", "Student", "Status"}, Arrays.stream(rows)
                .map(row -> new String[]{"A" + row.applicationId(), row.courseId() + " " + row.courseTitle(),
                        row.studentName(), row.status().name()}).toList());
    }

    private void courses(List<Course> courses) {
        table(new String[]{"Course ID", "Title", "Day / Time", "Location", "Period", "Credits",
                "Confirmed / Capacity", "Pending"}, courses.stream().map(row -> new String[]{
                row.courseId(), row.title(), DayOfWeek.of(row.dayOfWeek()).getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
                        + " " + row.startTime() + "-" + row.endTime(), row.location(), Integer.toString(row.periodId()),
                Integer.toString(row.credits()), row.confirmedCount() + "/" + row.capacity(),
                Long.toString(row.pendingCount())}).toList());
    }

    private void table(String[] headings, List<String[]> rows) {
        int[] widths = Arrays.stream(headings).mapToInt(String::length).toArray();
        for (String[] row : rows) {
            for (int i = 0; i < row.length; i++) {
                widths[i] = Math.max(widths[i], row[i].length());
            }
        }
        var format = new StringBuilder();
        for (int width : widths) {
            format.append("%-").append(width).append("s  ");
        }
        format.append("%n");
        out.printf(format.toString(), (Object[]) headings);
        for (String[] row : rows) {
            out.printf(format.toString(), (Object[]) row);
        }
    }

    private void applicationResult(Application application) {
        out.println("A" + application.applicationId() + " " + application.courseId() + " " + application.status());
    }

    private <T> T request(String method, String path, Object body, int expected, Class<T> type)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(7))
                .header("Accept", "application/json");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        var result = ClientMain.readResponse(http, request.build());
        if (result.statusCode() != expected) {
            var error = JSON.readValue(result.body(), ErrorResponse.class);
            throw new CommandFailure(error.error() + " (HTTP " + result.statusCode() + ")");
        }
        return expected == 204 ? null : JSON.readValue(result.body(), type);
    }

    private String username(String[] args) throws IOException {
        return args.length == 1 ? prompt("Username") : argument(args, 1, args[0] + " [username]");
    }

    private String prompt(String label) throws IOException {
        String value;
        if (console == null) {
            out.println(label + ":");
            value = input.readLine();
        } else {
            value = console.readLine("%s: ", label);
        }
        if (value == null) {
            throw new EOFException();
        }
        return value;
    }

    private String password() throws IOException {
        if (console == null) {
            return prompt("Password");
        }
        char[] value = console.readPassword("Password: ");
        if (value == null) {
            throw new EOFException();
        }
        try {
            return new String(value);
        } finally {
            Arrays.fill(value, '\0');
        }
    }

    private static Status status(String value) {
        if (value.equalsIgnoreCase("All")) {
            return null;
        }
        return Arrays.stream(Status.values()).filter(status -> status.name().equalsIgnoreCase(value)).findFirst()
                .orElseThrow(() -> new CommandFailure("Status must be All, Pending, Confirmed, Rejected, or Dropped."));
    }

    private static long applicationId(String[] args, int index, String usage) {
        String id = argument(args, index, usage).replaceFirst("(?i)^A", "");
        return Long.parseLong(id);
    }

    private static String argument(String[] args, int index, String usage) {
        if (args.length != index + 1) {
            throw new CommandFailure("Usage: " + usage);
        }
        return args[index];
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String segment(String value) {
        return encode(value).replace("+", "%20");
    }

    private static String query(String path, List<String> filters) {
        return filters.isEmpty() ? path : path + "?" + String.join("&", filters);
    }

    private static final class CommandFailure extends RuntimeException {
        private CommandFailure(String message) {
            super(message);
        }
    }
}
