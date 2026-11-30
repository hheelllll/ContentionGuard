package io.contentionguard.benchmark;

import com.zaxxer.hikari.HikariDataSource;
import io.contentionguard.server.transaction.BatchPolicy;
import io.contentionguard.server.transaction.JdbcTransactions;
import io.contentionguard.server.transaction.JdbcTransactions.Retry;
import io.contentionguard.server.transaction.JdbcTransactions.Strategy;
import io.contentionguard.verifier.HistoryVerifier;
import io.contentionguard.verifier.InvariantChecker;

import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

import static io.contentionguard.benchmark.OltpWorkload.Workload;

public final class OltpBenchmark {
    private static final List<Integer> WORKERS = List.of(1, 4, 8, 16, 32, 64);
    private static final int POOL = 32;
    private static final int QUEUE_CAPACITY = 128;
    private static final int WARM_REQUESTS = 160;
    private static final Retry RETRY = new Retry(5, 250_000, 4_000_000);
    private static final OperatingSystemMXBean OS = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final DateTimeFormatter RUN_TIME = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss").withZone(ZoneOffset.UTC);

    record Condition(Strategy strategy, Workload workload, int workers, double theta, int batchLimit, String profile) {
        Condition(Strategy strategy, Workload workload, int workers, double theta) {
            this(strategy, workload, workers, theta, 1, "");
        }
        BatchPolicy newPolicy() {
            return switch (strategy) {
                case P1_FIXED -> BatchPolicy.fixed(batchLimit);
                case P1_ADAPTIVE -> BatchPolicy.adaptive(batchLimit, BatchPolicy.Profile.valueOf(profile));
                default -> null;
            };
        }
    }
    record Trial(Condition condition, int repeat) {}
    record Epoch(int number, int from, int to, long startedNanos, long nanos, long boundaryNanos, long workerWaitNanos) {}
    record Measurement(List<OltpOperations.Result> results, long nanos, long javaCpuNanos, int maximumWaiting,
                       List<Epoch> epochs) {}
    private record PlanKey(Workload workload, int workers, double theta) {}
    private record Options(String mode, Path root, long seed, int repeats, boolean keep, SyntheticData.Scale scale,
                           int requests, Condition single, int batchLimit, String profile) {
        boolean phase7() { return isPhase7Mode(mode) || single != null && single.strategy().batched(); }
        static Options parse(String[] args) {
            var mode = args[0];
            if (!List.of("Check", "Pilot", "Full", "Single", "Test").contains(mode) && !isPhase7Mode(mode)) {
                throw new IllegalArgumentException("Unknown benchmark mode " + mode);
            }
            int repeats = Integer.parseInt(args[3]);
            var scale = SyntheticData.Scale.valueOf(args[5]);
            boolean formal = List.of("Full", "Phase7", "DynamicHotspot").contains(mode);
            int requests = Integer.parseInt(args[6]);
            if (repeats < 1 || formal && (repeats < 3 || scale != SyntheticData.Scale.LARGE
                    || !mode.equals("Full") && requests != 1500)) {
                throw new IllegalArgumentException("Formal runs require LARGE, at least three repeats and the frozen Phase 7 request count");
            }
            int batchLimit = args.length > 11 ? Integer.parseInt(args[11]) : 8;
            String profile = args.length > 12 ? args[12].toUpperCase(Locale.ROOT) : "CAUTIOUS";
            var selected = args.length > 7 ? Strategy.parse(args[7]) : Strategy.B1;
            Condition single = mode.equals("Single") ? config(selected, Workload.valueOf(args[8]),
                    Integer.parseInt(args[9]), Double.parseDouble(args[10]), batchLimit, profile) : null;
            if (single != null && (!WORKERS.contains(single.workers()) || !OltpWorkload.THETAS.contains(single.theta())
                    || single.workload() == Workload.CAP && single.theta() != 1.2)) {
                throw new IllegalArgumentException("Unsupported workers or theta for " + single);
            }
            return new Options(mode, Path.of(args[1]), Long.parseLong(args[2]), repeats, Boolean.parseBoolean(args[4]),
                    scale, requests, single, batchLimit, profile);
        }
    }

    private OltpBenchmark() {}

    private static boolean isPhase7Mode(String mode) {
        return List.of("BatchCheck", "BatchPilot", "AdaptiveCheck", "AdaptivePilot", "Phase7", "DynamicHotspot",
                "Capacity", "BatchTest").contains(mode);
    }

    private static Condition config(Strategy strategy, Workload workload, int workers, double theta, int limit, String profile) {
        return new Condition(strategy, workload, workers, theta, strategy.batched() ? limit : 1,
                strategy == Strategy.P1_ADAPTIVE ? profile : "");
    }

    public static void main(String[] args) throws Exception {
        var options = Options.parse(args);
        Files.createDirectories(options.root());
        String series = RUN_TIME.format(Instant.now()) + "-" + options.mode().toLowerCase(Locale.ROOT)
                + "-" + UUID.randomUUID().toString().substring(0, 8);
        var output = Files.createDirectory(options.root().resolve(series));
        System.out.println("[OLTP-OUTPUT] " + output.toAbsolutePath());
        try {
            if (options.phase7()) {
                var gate = new ArrayList<OltpBatchCorrectness.Configuration>();
                gate.add(new OltpBatchCorrectness.Configuration(Strategy.P1_FIXED, () -> BatchPolicy.fixed(8)));
                if (!List.of("BatchCheck", "BatchPilot").contains(options.mode())) {
                    var policies = options.mode().equals("AdaptivePilot") ? List.of(BatchPolicy.Profile.values())
                            : List.of(BatchPolicy.Profile.valueOf(options.profile()));
                    for (var p : policies) gate.add(new OltpBatchCorrectness.Configuration(Strategy.P1_ADAPTIVE,
                            () -> BatchPolicy.adaptive(8, p), p.name()));
                }
                OltpBatchCorrectness.run(output, gate);
            } else {
                OltpCorrectness.run(output);
            }
            if (!options.mode().endsWith("Check")) execute(options, series, output);
            if (options.mode().equals("Full")) {
                new OltpCharts(output.resolve("raw/benchmark-summary.csv")).report(output);
            }
        } catch (Exception failure) {
            System.err.println("OLTP run stopped. Partial evidence: " + output.toAbsolutePath());
            throw failure;
        }
    }

    static Set<Condition> matrix(String mode, Condition single) {
        return matrix(mode, single, 8, "CAUTIOUS");
    }

    static Set<Condition> matrix(String mode, Condition single, int batchLimit, String profile) {
        var conditions = new LinkedHashSet<Condition>();
        if (mode.equals("BatchPilot")) {
            for (int workers : List.of(16, 32, 64)) {
                for (double theta : List.of(0.8, 1.2)) {
                    conditions.add(new Condition(Strategy.B4, Workload.W1, workers, theta));
                    for (int batch : List.of(1, 2, 4, 8, 16)) {
                        conditions.add(new Condition(Strategy.P1_FIXED, Workload.W1, workers, theta, batch, ""));
                    }
                }
            }
            return conditions;
        }
        if (mode.equals("AdaptivePilot")) {
            var shapes = List.of(new Condition(Strategy.B1, Workload.W1, 32, 1.2),
                    new Condition(Strategy.B1, Workload.W1, 64, 1.2), new Condition(Strategy.B1, Workload.W1, 32, 0),
                    new Condition(Strategy.B1, Workload.W1, 4, 0), new Condition(Strategy.B1, Workload.W2, 32, 1.2),
                    new Condition(Strategy.B1, Workload.W3, 32, 1.2), new Condition(Strategy.B1, Workload.W4, 32, 1.2));
            for (var shape : shapes) {
                conditions.add(config(Strategy.P1_FIXED, shape.workload(), shape.workers(), shape.theta(), batchLimit, profile));
                for (var p : BatchPolicy.Profile.values()) {
                    conditions.add(config(Strategy.P1_ADAPTIVE, shape.workload(), shape.workers(), shape.theta(), batchLimit, p.name()));
                }
            }
            return conditions;
        }
        var strategies = switch (mode) {
            case "Phase7", "Capacity" -> List.of(Strategy.values());
            case "DynamicHotspot" -> List.of(Strategy.B1, Strategy.B4, Strategy.P1_FIXED, Strategy.P1_ADAPTIVE);
            case "BatchTest" -> List.of(Strategy.B4, Strategy.P1_FIXED, Strategy.P1_ADAPTIVE);
            default -> Strategy.BASELINES;
        };
        for (var strategy : strategies) {
            switch (mode) {
                case "Pilot" -> {
                    for (var kind : List.of(Workload.W1, Workload.W2)) {
                        for (double theta : List.of(0.0, 1.2)) {
                            for (int workers : List.of(1, 16, 64)) conditions.add(new Condition(strategy, kind, workers, theta));
                        }
                    }
                }
                case "Full", "Phase7" -> {
                    for (int workers : WORKERS) conditions.add(config(strategy, Workload.W1, workers, 1.2, batchLimit, profile));
                    for (double theta : OltpWorkload.THETAS) {
                        conditions.add(config(strategy, Workload.W1, 32, theta, batchLimit, profile));
                    }
                    for (var kind : List.of(Workload.W2, Workload.W3, Workload.W4)) {
                        conditions.add(config(strategy, kind, 32, 1.2, batchLimit, profile));
                    }
                }
                case "Capacity" -> conditions.add(config(strategy, Workload.CAP, 32, 1.2, batchLimit, profile));
                case "DynamicHotspot" -> conditions.add(config(strategy, Workload.W5, 32, 1.2, batchLimit, profile));
                case "BatchTest" -> conditions.add(config(strategy, Workload.W4, 4, 1.2, batchLimit, profile));
                case "Single" -> conditions.add(single);
                case "Test" -> conditions.add(new Condition(strategy, Workload.W4, 4, 1.2));
                default -> throw new IllegalArgumentException(mode);
            }
        }
        return conditions;
    }

    private static void execute(Options options, String series, Path output) throws Exception {
        var workload = new OltpWorkload(options.requests(), options.seed(), options.scale(), options.mode().equals("DynamicHotspot"));
        var conditions = matrix(options.mode(), options.single(), options.batchLimit(), options.profile());
        var trials = new ArrayList<Trial>();
        for (int repeat = 1; repeat <= options.repeats(); repeat++) {
            var block = new ArrayList<Trial>();
            for (var condition : conditions) block.add(new Trial(condition, repeat));
            Collections.shuffle(block, new Random(options.seed() + repeat));
            trials.addAll(block);
        }
        if (options.mode().equals("Full")) {
            var capacity = new ArrayList<Trial>();
            for (var strategy : Strategy.BASELINES) capacity.add(new Trial(new Condition(strategy, Workload.CAP, 32, 1.2), 1));
            Collections.shuffle(capacity, new Random(options.seed() + 10_000));
            trials.addAll(capacity);
        }
        var raw = Files.createDirectory(output.resolve("raw"));
        writePlans(output, raw, workload, trials);
        var env = System.getenv();
        String commit = env.getOrDefault("CG_OLTP_COMMIT", "unrecorded");
        String source = env.getOrDefault("CG_OLTP_SOURCE", "unrecorded");
        try (var instance = new OltpDatabase(workload, options.keep(), options.phase7() ? 7 : 6)) {
            var db = instance.db;
            System.out.println("[OLTP-SCHEMA] " + instance.schema);
            String dataset = instance.load(options.scale(), options.seed(), output);
            try (var configuration = new Csv(output, "environment.csv", "name,value")) {
                configuration.row("mode", options.mode());
                configuration.row("batch_limit", options.batchLimit());
                configuration.row("adaptive_profile", options.profile());
                configuration.row("aggregation_wait_ns", 0);
                configuration.row("adaptive_alpha", BatchPolicy.Adaptive.ALPHA);
                configuration.row("adaptive_idle_half_life_ns", BatchPolicy.Adaptive.IDLE_HALF_LIFE_NS);
                for (var p : BatchPolicy.Profile.values()) {
                    configuration.row(p.name() + "_medium_entry", p.mediumEntry);
                    configuration.row(p.name() + "_hot_entry", p.hotEntry);
                    configuration.row(p.name() + "_exit_fraction", p.exitFraction);
                }
                configuration.row("source_commit", commit);
                configuration.row("source_tree_sha256", source);
                configuration.row("OS", System.getProperty("os.name") + " " + System.getProperty("os.version")
                        + " " + System.getProperty("os.arch"));
                configuration.row("CPU", env.getOrDefault("CG_OLTP_CPU", "unrecorded"));
                configuration.row("logical_cores", Runtime.getRuntime().availableProcessors());
                configuration.row("RAM_bytes", env.getOrDefault("CG_OLTP_RAM", "unrecorded"));
                configuration.row("JVM", System.getProperty("java.vendor") + " " + System.getProperty("java.runtime.version"));
                configuration.row("JVM_args", ManagementFactory.getRuntimeMXBean().getInputArguments());
                configuration.row("heap_max_bytes", Runtime.getRuntime().maxMemory());
                configuration.row("driver", db.getMetaData().getDriverVersion());
                configuration.row("prepareThreshold", 0);
                configuration.row("maximum_pool_size", POOL);
                configuration.row("minimum_idle", 0);
                configuration.row("pool_timeout_ms", 10_000);
                configuration.row("queue_capacity_total", QUEUE_CAPACITY);
                configuration.row("max_attempts", RETRY.attempts());
                configuration.row("retry_base_ns", RETRY.baseNanos());
                configuration.row("retry_max_ns", RETRY.maxNanos());
                configuration.row("jitter", "uniform half-to-full of bounded exponential delay");
                configuration.row("warmup_requests_max", WARM_REQUESTS);
                configuration.row("warmup_selection", "first min(plan size, 160) requests, same worker assignment");
                configuration.row("request_boundary", "closed-loop direct business layer, no HTTP");
                configuration.row("index_configuration", "IDX1");
                configuration.row("matrix_order", "repeat blocks shuffled by java.util.Random(seed + repeat)");
                for (var pair : LabDatabase.list(db, """
                        SELECT name, current_setting(name) FROM unnest(ARRAY[
                            'server_version','server_version_num','max_connections','shared_buffers','work_mem',
                            'maintenance_work_mem','effective_cache_size','synchronous_commit','fsync','full_page_writes',
                            'wal_level','max_wal_size','checkpoint_timeout','default_transaction_isolation','deadlock_timeout',
                            'max_pred_locks_per_transaction','track_counts','track_io_timing','autovacuum','TimeZone']) AS t(name)
                        """, r -> List.of(r.getString(1), r.getString(2)))) {
                    configuration.row(pair.getFirst(), pair.getLast());
                }
            }
            var initial = HistoryVerifier.snapshot(db, instance.schema, OltpWorkload.PREFIX);
            var initialTotals = instance.totals();
            if (!InvariantChecker.check(db, instance.schema).isPassed()) {
                throw new IllegalStateException("Initial dataset violates enrollment invariants");
            }
            try (var pool = OltpDatabase.pool(instance.schema, POOL);
                 var metrics = new OltpMetrics(raw, options.mode())) {
                // Remove pool-creation differences from each request window.
                var connections = new ArrayList<java.sql.Connection>(POOL);
                try {
                    for (int i = 0; i < POOL; i++) connections.add(pool.getConnection());
                } finally {
                    for (var connection : connections) connection.close();
                }
                int order = 0;
                for (var trial : trials) {
                    var condition = trial.condition();
                    var plan = workload.plans.get(new OltpWorkload.Key(condition.workload(), condition.theta()));
                    var fingerprint = plan.fingerprint(condition.workers());
                    var id = series + "-" + String.format(Locale.ROOT, "%03d", ++order);
                    System.out.printf(Locale.ROOT, "[OLTP-RUN] %d/%d %s %s workers=%d theta=%.1f limit=%d profile=%s repeat=%d%n",
                            order, trials.size(), condition.strategy(), condition.workload(), condition.workers(),
                            condition.theta(), condition.batchLimit(), condition.profile(), trial.repeat());
                    instance.reset();
                    var warm = timed(pool, instance.schema, condition, workload.admin,
                            plan.requests().subList(0, Math.min(WARM_REQUESTS, plan.requests().size())));
                    if (unexpected(warm)) throw new IllegalStateException("Unexpected warm-up error in " + id + ": " + firstError(warm));
                    instance.reset();
                    if (!initial.equals(HistoryVerifier.snapshot(db, instance.schema, OltpWorkload.PREFIX))) {
                        throw new IllegalStateException("Delta reset changed initial state " + id);
                    }
                    var pgBefore = instance.stats();
                    var sample = timed(pool, instance.schema, condition, workload.admin, plan.requests());
                    var pgAfter = instance.stats();
                    var history = HistoryVerifier.verify(initial, HistoryVerifier.snapshot(db, instance.schema, OltpWorkload.PREFIX),
                            sample.results().stream().filter(r -> !r.request().kind().read()).map(OltpOperations.Result::history).toList());
                    var snapshot = InvariantChecker.check(db, instance.schema);
                    boolean global = instance.conserved(instance.totals(), initialTotals, history.counts());
                    metrics.run(id, order, commit, source, dataset, fingerprint, condition, options.seed(), trial.repeat(),
                            sample, snapshot, history, global, pgAfter.after(pgBefore));
                    System.out.printf(Locale.ROOT, "[OLTP-DONE] %s requests=%d seconds=%.3f violations=%d effects=%s%n",
                            id, sample.results().size(), sample.nanos() / 1e9, snapshot.getTotalViolations(), history.effects());
                    if (!snapshot.isPassed() || !history.isPassed() || !global || unexpected(sample)) {
                        throw new IllegalStateException("Verification or execution failed in " + id + ": "
                                + history.issues() + " / " + snapshot + " / " + firstError(sample));
                    }
                }
            }
        }
    }

    private static boolean unexpected(Measurement sample) {
        return sample.results().stream().anyMatch(OltpBenchmark::unexpected);
    }

    private static String firstError(Measurement sample) {
        return sample.results().stream().filter(OltpBenchmark::unexpected).findFirst()
                .map(r -> r.request().id() + " " + r.reason() + " " + r.outcome())
                .orElse("");
    }

    private static boolean unexpected(OltpOperations.Result result) {
        return List.of("ERROR", "BATCH_FAILED", "UNKNOWN_COMMIT_OUTCOME").contains(result.outcome())
                || result.lastAttempt() != null && result.lastAttempt().batch() != null
                   && result.lastAttempt().batch().batch().failed();
    }

    private static Measurement timed(HikariDataSource pool, String schema, Condition condition, long admin,
                                     List<OltpOperations.Request> requests) throws Exception {
        try (var tx = JdbcTransactions.experiment(pool, schema, condition.strategy(), RETRY, QUEUE_CAPACITY, null,
                     condition.newPolicy(), null);
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var services = new OltpOperations(tx, admin);
            var ready = new CountDownLatch(condition.workers());
            var start = new CountDownLatch(1);
            var results = new OltpOperations.Result[requests.size()];
            var workers = new ArrayList<Future<Long>>();
            boolean migration = condition.workload() == Workload.W5 && requests.size() == 3 * OltpWorkload.W5_EPOCH_SIZE;
            var starts = new AtomicLongArray(3);
            var ends = new AtomicLongArray(3);
            var waits = new AtomicLongArray(3);
            var epoch = new AtomicInteger(0);
            var barrier = migration ? new CyclicBarrier(condition.workers(),
                    () -> starts.set(epoch.incrementAndGet(), System.nanoTime())) : null;
            for (int i = 0; i < condition.workers(); i++) {
                int worker = i;
                workers.add(threads.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new TimeoutException("Experiment start gate");
                    if (!migration) {
                        for (int j = worker; j < requests.size(); j += condition.workers()) results[j] = services.execute(requests.get(j));
                        return System.nanoTime();
                    }
                    long ended = 0;
                    for (int block = 0; block < 3; block++) {
                        int from = block * OltpWorkload.W5_EPOCH_SIZE;
                        int to = from + OltpWorkload.W5_EPOCH_SIZE;
                        for (int j = from + Math.floorMod(worker - from, condition.workers()); j < to; j += condition.workers()) {
                            results[j] = services.execute(requests.get(j));
                        }
                        ended = System.nanoTime();
                        ends.accumulateAndGet(block, ended, Math::max);
                        if (block < 2) {
                            barrier.await(30, TimeUnit.SECONDS);
                            waits.addAndGet(block, System.nanoTime() - ended);
                        }
                    }
                    return ended;
                }));
            }
            try {
                if (!ready.await(10, TimeUnit.SECONDS)) throw new TimeoutException("Worker initialization");
                long cpuBefore = OS.getProcessCpuTime();
                long began = System.nanoTime();
                long deadline = began + TimeUnit.MINUTES.toNanos(2);
                starts.set(0, began);
                start.countDown();
                long finished = began;
                for (var worker : workers) finished = Math.max(finished, worker.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
                long cpuAfter = OS.getProcessCpuTime();
                var epochs = new ArrayList<Epoch>();
                if (migration) {
                    for (int block = 0; block < 3; block++) {
                        int from = block * OltpWorkload.W5_EPOCH_SIZE;
                        long boundary = block < 2 ? starts.get(block + 1) - ends.get(block) : 0;
                        epochs.add(new Epoch(block + 1, from, from + OltpWorkload.W5_EPOCH_SIZE,
                                starts.get(block), ends.get(block) - starts.get(block), boundary, waits.get(block)));
                    }
                }
                return new Measurement(List.copyOf(Arrays.asList(results)), finished - began, cpuAfter - cpuBefore,
                        tx.maximumQueueWaiting(), List.copyOf(epochs));
            } finally {
                for (var worker : workers) if (!worker.isDone()) worker.cancel(true);
            }
        }
    }

    private static void writePlans(Path output, Path raw, OltpWorkload workload, List<Trial> trials) throws Exception {
        var seen = new LinkedHashSet<PlanKey>();
        try (var summary = new Csv(output, "workload-summary.csv",
                     "workload,workers,theta,requests,fingerprint,top_course,top_course_share,top10_course_share,top_student,"
                             + "top_student_share,approve,apply,drop,read,distinct_courses,distinct_students");
             var loads = new Csv(raw, "resource-loads.csv.gz", "workload,theta,resource_type,key,requests");
             var targets = new Csv(raw, "target-courses.csv.gz", "course,capacity,initial_pending,initial_confirmed,initial_remaining");
             var lines = new Csv(raw, "workload-requests.csv.gz", "workload,workers,theta,fingerprint,request,worker,operation,"
                     + "student,course,application")) {
            var seedCounts = new java.util.HashMap<String, long[]>();
            for (var seed : workload.seeds) seedCounts.computeIfAbsent(seed.course(), key -> new long[2])[seed.confirmed() ? 1 : 0]++;
            for (var course : workload.courses.values()) {
                var counts = seedCounts.getOrDefault(course.id(), new long[2]);
                targets.row(course.id(), course.capacity(), counts[0], counts[1], course.capacity() - counts[1]);
            }
            var distributions = new LinkedHashSet<OltpWorkload.Key>();
            for (var trial : trials) {
                var condition = trial.condition();
                var key = new PlanKey(condition.workload(), condition.workers(), condition.theta());
                if (!seen.add(key)) continue;
                var type = new OltpWorkload.Key(condition.workload(), condition.theta());
                var plan = workload.plans.get(type);
                String fingerprint = plan.fingerprint(condition.workers());
                for (int i = 0; i < plan.requests().size(); i++) {
                    var request = plan.requests().get(i);
                    lines.row(condition.workload(), condition.workers(), condition.theta(), fingerprint, request.id(),
                            i % condition.workers(), request.kind(), request.student(), request.course(), request.application());
                }
                var courses = rank(plan.courseLoads());
                var students = rank(plan.studentLoads());
                if (distributions.add(type)) {
                    for (var course : courses) loads.row(plan.workload(), plan.theta(), "course", course.getKey(), course.getValue());
                    for (var student : students) loads.row(plan.workload(), plan.theta(), "student", student.getKey(), student.getValue());
                }
                double size = plan.requests().size();
                summary.row(plan.workload(), condition.workers(), plan.theta(), (int) size, fingerprint, courses.getFirst().getKey(),
                        courses.getFirst().getValue() / size, courses.stream().limit(10).mapToLong(java.util.Map.Entry::getValue).sum() / size,
                        students.getFirst().getKey(), students.getFirst().getValue() / size, count(plan, OltpOperations.Kind.APPROVE),
                        count(plan, OltpOperations.Kind.APPLY), count(plan, OltpOperations.Kind.DROP),
                        plan.requests().stream().filter(r -> r.kind().read()).count(), courses.size(), students.size());
            }
        }
    }

    private static <K extends Comparable<K>> List<java.util.Map.Entry<K, Long>> rank(java.util.Map<K, Long> loads) {
        return loads.entrySet().stream().sorted(java.util.Map.Entry.<K, Long>comparingByValue().reversed()
                .thenComparing(java.util.Map.Entry.comparingByKey())).toList();
    }

    private static long count(OltpWorkload.Plan plan, OltpOperations.Kind kind) {
        return plan.requests().stream().filter(request -> request.kind() == kind).count();
    }
}
