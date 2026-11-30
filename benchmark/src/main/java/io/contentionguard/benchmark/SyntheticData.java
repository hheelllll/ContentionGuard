package io.contentionguard.benchmark;

import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.io.StringReader;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.SplittableRandom;

public final class SyntheticData {
    public enum Scale {
        SMALL(1_000, 5, 100, 2, 10_000),
        MEDIUM(10_000, 10, 1_000, 4, 100_000),
        LARGE(50_000, 20, 5_000, 8, 500_000);

        public final int students, admins, courses, periods, applications;

        Scale(int students, int admins, int courses, int periods, int applications) {
            this.students = students;
            this.admins = admins;
            this.courses = courses;
            this.periods = periods;
            this.applications = applications;
        }
    }

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private enum Status { Pending, Confirmed, Rejected, Dropped }

    private record Course(int number, String id, int day, int startSlot, int endSlot, int credits, int capacity) {
        long timeMask() {
            return ((1L << (endSlot - startSlot)) - 1) << startSlot;
        }
    }

    private static final class Enrollments {
        private final HashSet<Integer> active = new HashSet<>();
        private final long[] occupied = new long[7];
        private int credits;

        boolean allows(Course course, int creditLimit) {
            return !active.contains(course.number()) && credits + course.credits() <= creditLimit
                    && (occupied[course.day() - 1] & course.timeMask()) == 0;
        }

        void record(Course course, Status status) {
            if (status == Status.Pending || status == Status.Confirmed) {
                active.add(course.number());
            }
            if (status == Status.Confirmed) {
                credits += course.credits();
                occupied[course.day() - 1] |= course.timeMask();
            }
        }
    }

    private SyntheticData() {
    }

    // The caller owns the transaction and supplies an empty schema with the canonical DDL.
    public static void load(Connection db, Scale scale, long seed, LocalDate baseDate)
            throws SQLException, IOException, GeneralSecurityException {
        var random = new SplittableRandom(seed);
        var copy = db.unwrap(PGConnection.class).getCopyAPI();
        var starts = new OffsetDateTime[scale.periods];
        var periods = new CopyRows(copy, "registration_periods (period_id, term_name, start_at, end_at)");
        for (int i = 0; i < starts.length; i++) {
            var day = baseDate.minusDays(14).minusWeeks(16L * (starts.length - 1 - i));
            starts[i] = day.atStartOfDay(ZONE).toOffsetDateTime();
            periods.row(i + 1, "Synthetic term " + (i + 1), starts[i],
                    day.plusDays(22).atStartOfDay(ZONE).toOffsetDateTime());
        }
        periods.flush();

        int[] limits = users(copy, scale, starts[0], random.split());
        var courses = courses(copy, scale, random.split());
        applications(copy, scale, starts, limits, courses, random.split());

        LabDatabase.execute(db, """
                SELECT setval(pg_get_serial_sequence('users', 'user_id'), (SELECT max(user_id) FROM users)),
                       setval(pg_get_serial_sequence('registration_periods', 'period_id'),
                              (SELECT max(period_id) FROM registration_periods)),
                       setval(pg_get_serial_sequence('course_applications', 'application_id'),
                              (SELECT max(application_id) FROM course_applications))
                """);
    }

    private static int[] users(CopyManager copy, Scale scale, OffsetDateTime firstWindow, SplittableRandom random)
            throws SQLException, IOException, GeneralSecurityException {
        var users = new CopyRows(copy, "users (user_id, username, password_hash, full_name, role, max_credits, created_at)");
        var created = firstWindow.minusDays(1);
        String hash = fixtureHash();
        int[] limits = new int[scale.students + 1];
        for (int id = 1; id <= scale.students; id++) {
            int limit = switch (random.nextInt(5)) {
                case 0 -> 15;
                case 1 -> 21;
                default -> 18;
            };
            limits[id] = limit;
            users.row(id, "synthetic_student_" + id, hash, "Synthetic Student " + id, "STUDENT", limit, created);
        }
        for (int id = 1; id <= scale.admins; id++) {
            users.row(scale.students + id, "synthetic_admin_" + id, hash, "Synthetic Administrator " + id,
                    "ADMIN", 18, created);
        }
        users.flush();
        return limits;
    }

    private static List<List<Course>> courses(CopyManager copy, Scale scale, SplittableRandom random)
            throws SQLException, IOException {
        var rows = new CopyRows(copy,
                "courses (course_id, period_id, title, day_of_week, start_time, end_time, location, credits, capacity)");
        var byPeriod = new ArrayList<List<Course>>();
        for (int i = 0; i < scale.periods; i++) {
            byPeriod.add(new ArrayList<>());
        }
        for (int i = 0; i < scale.courses; i++) {
            int period = i % scale.periods;
            int ordinal = i / scale.periods;
            int day = ordinal < 3 ? (ordinal == 2 ? 2 : 1) : random.nextInt(1, 8);
            int start = ordinal < 3 ? (ordinal == 1 ? 20 : 18) : random.nextInt(16, 37);
            int end = start + (ordinal < 3 ? 3 : random.nextInt(2, 5));
            int credits = random.nextInt(1, 7);
            int capacity = random.nextInt(24, 121);
            String id = courseId(i + 1);
            byPeriod.get(period).add(new Course(i + 1, id, day, start, end, credits, capacity));
            rows.row(id, period + 1, "Synthetic Course " + (i + 1), day,
                    LocalTime.ofSecondOfDay(start * 1800L), LocalTime.ofSecondOfDay(end * 1800L),
                    "Room " + (101 + i % 80), credits, capacity);
        }
        rows.flush();
        return byPeriod;
    }

    static String courseId(int number) {
        return "S" + Integer.toString(100_000 + number);
    }

    private static void applications(CopyManager copy, Scale scale, OffsetDateTime[] starts, int[] limits,
                                     List<List<Course>> byPeriod, SplittableRandom random)
            throws SQLException, IOException {
        var rows = new CopyRows(copy,
                "course_applications (application_id, student_id, course_id, status, created_at, decided_at, decided_by)");
        int nextId = 1;
        int hotStudents = scale.students / 25;
        int[] filled = new int[scale.courses + 1];
        for (int p = 0; p < scale.periods; p++) {
            List<Course> offered = byPeriod.get(p);
            List<Course> hot = new ArrayList<>(), ordinary = new ArrayList<>();
            for (int i = 0; i < offered.size(); i++) {
                switch (i % 10) {
                    case 3, 4 -> hot.add(offered.get(i));
                    case 9 -> { }  // A regular set of offerings has no applications.
                    default -> ordinary.add(offered.get(i));
                }
            }
            var enrollments = new Enrollments[scale.students + 1];
            int count = scale.applications / scale.periods + (p < scale.applications % scale.periods ? 1 : 0);
            for (int i = 0; i < count; i++) {
                var status = i == 0 ? Status.Confirmed : pickStatus(random.nextInt(100));
                for (int attempt = 0; ; attempt++) {
                    if (attempt == 1000) {
                        throw new IllegalStateException("No eligible application for row " + nextId + " in term " + (p + 1));
                    }
                    int student = i == 0 ? 1 : random.nextInt(100) < 44
                            ? random.nextInt(2, hotStudents + 2) : random.nextInt(hotStudents + 2, scale.students + 1);
                    var pool = random.nextInt(100) < 56 ? hot : ordinary;
                    Course course = i == 0 ? offered.getFirst() : pool.get(random.nextInt(pool.size()));
                    var current = enrollments[student];
                    if (current == null) {
                        current = new Enrollments();
                        enrollments[student] = current;
                    }
                    if (filled[course.number()] == course.capacity() || !current.allows(course, limits[student])) {
                        continue;
                    }

                    var created = starts[p].plusSeconds(60 + 16L * i);
                    var decided = status == Status.Pending ? null : created.plusSeconds(random.nextInt(2, 13));
                    Integer admin = decided == null ? null : scale.students + random.nextInt(1, scale.admins + 1);
                    rows.row(nextId++, student, course.id(), status, created, decided, admin);
                    // A Dropped record represents admission and a drop before the next application.
                    current.record(course, status);
                    if (status == Status.Confirmed) {
                        filled[course.number()]++;
                    }
                    break;
                }
            }
        }
        rows.flush();
    }

    private static Status pickStatus(int roll) {
        if (roll < 46) return Status.Rejected;
        if (roll < 62) return Status.Dropped;
        if (roll < 80) return Status.Pending;
        return Status.Confirmed;
    }

    private static String fixtureHash() throws GeneralSecurityException {
        var salt = HexFormat.of().parseHex("e771ce44260ae8be5727bc249061ed53");
        var spec = new PBEKeySpec("synthetic-dataset-only".toCharArray(), salt, 100_000, 256);
        try {
            var codec = Base64.getEncoder();
            var hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return "pbkdf2-sha256$100000$" + codec.encodeToString(salt) + "$" + codec.encodeToString(hash);
        } finally {
            spec.clearPassword();
        }
    }

    private static final class CopyRows {
        private final CopyManager copy;
        private final String command;
        private final StringBuilder data = new StringBuilder();

        private CopyRows(CopyManager copy, String target) {
            this.copy = copy;
            command = "COPY " + target + " FROM STDIN";
        }

        void row(Object... columns) throws SQLException, IOException {
            for (int i = 0; i < columns.length; i++) {
                if (i > 0) data.append('\t');
                data.append(columns[i] == null ? "\\N" : columns[i]);
            }
            data.append('\n');
            if (data.length() >= 1_048_576) flush();
        }

        void flush() throws SQLException, IOException {
            if (!data.isEmpty()) {
                copy.copyIn(command, new StringReader(data.toString()));
                data.setLength(0);
            }
        }
    }
}
