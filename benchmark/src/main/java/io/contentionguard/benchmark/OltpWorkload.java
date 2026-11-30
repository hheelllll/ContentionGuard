package io.contentionguard.benchmark;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import static io.contentionguard.benchmark.OltpOperations.Kind.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class OltpWorkload {
    enum Workload { W1, W2, W3, W4, CAP, W5 }

    record Course(String id, int day, LocalTime start, LocalTime end, int credits, int capacity) {}
    record Seed(long id, long student, String course, boolean confirmed) {}
    record Plan(Workload workload, double theta, List<OltpOperations.Request> requests) {
        String fingerprint(int workers) {
            var digest = digest();
            for (int i = 0; i < requests.size(); i++) {
                var request = requests.get(i);
                var row = request.id() + "," + i % workers + "," + request.kind() + "," + request.student()
                        + "," + request.course() + "," + request.application() + "\n";
                digest.update(row.getBytes(UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        }

        Map<String, Long> courseLoads() {
            return distribution(OltpOperations.Request::course, READ_APPLICATIONS);
        }

        Map<Long, Long> studentLoads() {
            return distribution(OltpOperations.Request::student, READ_COURSE, READ_STATISTICS);
        }

        private <K extends Comparable<K>> Map<K, Long> distribution(Function<OltpOperations.Request, K> key,
                                                                 OltpOperations.Kind... excluded) {
            var omitted = List.of(excluded);
            return requests.stream().filter(request -> !omitted.contains(request.kind())).collect(Collectors.groupingBy(key, TreeMap::new, Collectors.counting()));
        }
    }

    record Key(Workload workload, double theta) {}
    private record Slot(Workload workload, String course, OltpOperations.Kind kind, int position) {}
    private record Pair(long student, String course) {}

    static final String PREFIX = "P6_";
    static final List<Double> THETAS = List.of(0.0, 0.8, 1.2);
    private static final int COURSE_RANKS = 48;
    private static final int STUDENT_RANKS = 256;
    private static final int CAPACITY_REQUESTS = 64;
    static final int W5_EPOCH_SIZE = 1500;
    static final List<String> W5_HOT_COURSES = List.of("P6_W1_0000", "P6_W1_0024");

    final Map<Key, Plan> plans = new LinkedHashMap<>();
    final Map<String, Course> courses = new TreeMap<>();
    final List<Seed> seeds = new ArrayList<>();
    final long admin;
    final long lastApplication;
    final long lastStudent;

    private final Map<Slot, Long> uniqueStudents = new HashMap<>();
    private final Map<Pair, Seed> seededPairs = new HashMap<>();
    private final Map<String, Integer> ranks = new TreeMap<>();
    private final long backgroundStudents;
    private final long backgroundApplications;

    OltpWorkload(int requests, long seed, SyntheticData.Scale scale) { this(requests, seed, scale, false); }

    OltpWorkload(int requests, long seed, SyntheticData.Scale scale, boolean dynamic) {
        if (requests < 20 || requests > 3000 || requests % 20 != 0) {
            throw new IllegalArgumentException("Request count must be a multiple of 20 between 20 and 3000");
        }
        backgroundStudents = scale.students;
        backgroundApplications = scale.applications;
        admin = backgroundStudents + 1;
        int spread = Integer.highestOneBit(requests - 1) * 2;
        for (var workload : List.of(Workload.W1, Workload.W2, Workload.W3, Workload.W4, Workload.CAP)) {
            for (double theta : workload == Workload.CAP ? List.of(1.2) : THETAS) {
                int count = workload == Workload.CAP ? CAPACITY_REQUESTS : requests;
                var random = new SplittableRandom(seed ^ (workload.ordinal() * 1009L + Double.doubleToLongBits(theta)));
                var plan = generate(workload, theta, count, spread, random);
                plans.put(new Key(workload, theta), plan);
            }
        }
        if (dynamic) plans.put(new Key(Workload.W5, 1.2), dynamic(seed));
        var pending = new HashMap<String, Integer>();
        var confirmed = new HashMap<String, Integer>();
        for (var row : seeds) (row.confirmed() ? confirmed : pending).merge(row.course(), 1, Integer::sum);

        for (var entry : ranks.entrySet()) {
            String id = entry.getKey();
            int rank = entry.getValue();
            boolean crossCourse = id.startsWith("P6_W2_");
            int day = crossCourse ? 1 + rank % 7 : 1 + rank % 5;
            var start = LocalTime.of(8, 0).plusMinutes((crossCourse ? rank / 7 % 16 : rank % 9) * 45L);
            int approvals = pending.getOrDefault(id, 0);
            int drops = confirmed.getOrDefault(id, 0);
            int capacity = id.startsWith("P6_CAP") ? 2
                    : drops + (id.startsWith("P6_W3_") ? Math.max(2, (approvals + 1) / 2) : approvals + 8);
            courses.put(id, new Course(id, day, start, start.plusMinutes(crossCourse && rank % 3 == 0 ? 90 : 45),
                    crossCourse ? 2 + rank % 3 : 3, capacity));
        }
        lastApplication = backgroundApplications + seeds.size();
        lastStudent = STUDENT_RANKS + uniqueStudents.size();
        if (lastStudent > backgroundStudents) {
            throw new IllegalStateException("Active student slice exceeds background");
        }
    }

    private Plan generate(Workload workload, double theta, int count, int spread, SplittableRandom random) {
        var zipf = new Zipf(workload == Workload.W2 ? STUDENT_RANKS : COURSE_RANKS, theta);
        var ordinal = new HashMap<Slot, Integer>();
        var occurrences = new int[STUDENT_RANKS];
        var requests = new ArrayList<OltpOperations.Request>(count);
        for (int i = 0; i < count; i++) {
            int draw = zipf.draw(random);
            int rank = switch (workload) {
                case CAP -> 0;
                case W2 -> (53 * draw + 57 * occurrences[draw]++) % spread;
                default -> draw;
            };
            String course = PREFIX + workload + "_" + String.format(Locale.ROOT, "%04d", rank);
            ranks.put(course, rank);
            var kind = switch (workload) {
                case W3 -> i % 2 == 0 ? APPROVE : DROP;
                case W4 -> switch (i % 20) {
                    case 2, 10, 16 -> APPROVE;
                    case 5, 13 -> APPLY;
                    case 19 -> DROP;
                    default -> switch (i % 3) {
                        case 0 -> READ_APPLICATIONS;
                        case 1 -> READ_COURSE;
                        default -> READ_STATISTICS;
                    };
                };
                default -> APPROVE;
            };
            long student;
            if (kind.read()) {
                student = 1 + random.nextLong(backgroundStudents);
            } else if (workload == Workload.W2) {
                student = 1L + draw;
            } else {
                int next = ordinal.merge(new Slot(workload, course, kind, 0), 1, Integer::sum);
                student = uniqueStudents.computeIfAbsent(new Slot(workload, course, kind, next),
                        unused -> 1L + STUDENT_RANKS + uniqueStudents.size());
            }
            Long id = null;
            if (kind == APPROVE || kind == DROP) {
                var target = seededPairs.computeIfAbsent(new Pair(student, course), pair -> {
                    var row = new Seed(backgroundApplications + seeds.size() + 1, student, course, kind == DROP);
                    seeds.add(row);
                    return row;
                });
                id = target.id();
            }
            requests.add(new OltpOperations.Request(workload + "-" + (i + 1), kind, student, course, id));
        }
        if (workload == Workload.W3 || workload == Workload.W4) {
            for (int i = requests.size() - 1; i > 0; i--) {
                java.util.Collections.swap(requests, i, random.nextInt(i + 1));
            }
        }
        return new Plan(workload, theta, List.copyOf(requests));
    }

    private Plan dynamic(long seed) {
        var random = new SplittableRandom(seed ^ 0x57350000L);
        var requests = new ArrayList<OltpOperations.Request>(3 * W5_EPOCH_SIZE);
        for (int epoch = 0; epoch < 3; epoch++) {
            var zipf = new Zipf(COURSE_RANKS, epoch == 0 ? 0 : 1.2);
            for (int j = 0; j < W5_EPOCH_SIZE; j++) {
                int rank = (zipf.draw(random) + (epoch == 2 ? COURSE_RANKS / 2 : 0)) % COURSE_RANKS;
                String course = PREFIX + "W1_" + String.format(Locale.ROOT, "%04d", rank);
                ranks.put(course, rank);
                long student = 1L + STUDENT_RANKS + uniqueStudents.size();
                int ordinal = requests.size() + 1;
                uniqueStudents.put(new Slot(Workload.W5, course, APPROVE, ordinal), student);
                long id = backgroundApplications + seeds.size() + 1;
                seeds.add(new Seed(id, student, course, false));
                requests.add(new OltpOperations.Request("W5-" + ordinal, APPROVE, student, course, id));
            }
        }
        return new Plan(Workload.W5, 1.2, List.copyOf(requests));
    }

    static final class Zipf {
        private final double[] cumulative;

        Zipf(int ranks, double theta) {
            cumulative = new double[ranks];
            double sum = 0;
            for (int rank = 1; rank <= ranks; rank++) {
                sum += Math.pow(rank, -theta);
                cumulative[rank - 1] = sum;
            }
            for (int i = 0; i < ranks; i++) cumulative[i] /= sum;
        }

        int draw(SplittableRandom random) {
            int match = Arrays.binarySearch(cumulative, random.nextDouble());
            return match < 0 ? -match - 1 : match;
        }
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }
}
