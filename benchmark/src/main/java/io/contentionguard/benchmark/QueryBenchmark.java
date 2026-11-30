package io.contentionguard.benchmark;

import com.sun.management.OperatingSystemMXBean;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;

import static io.contentionguard.benchmark.LabDatabase.execute;
import static io.contentionguard.benchmark.SyntheticData.Scale;

public final class QueryBenchmark {
    private static final int WARMUPS = 3;
    private static final int MEASUREMENTS = 10;

    private enum IndexConfig {
        IDX0(false, false), IDX1(true, false), IDX2(false, true), IDX3(true, true);

        private final boolean groupA, groupB;

        IndexConfig(boolean groupA, boolean groupB) {
            this.groupA = groupA;
            this.groupB = groupB;
        }

        void switchFrom(Connection db, IndexConfig old) throws SQLException, IOException {
            if (old.groupA && !groupA) indexScript(db, false, "a");
            if (old.groupB && !groupB) indexScript(db, false, "b");
            if (groupA && !old.groupA) indexScript(db, true, "a");
            if (groupB && !old.groupB) indexScript(db, true, "b");
        }

        private static void indexScript(Connection db, boolean create, String group) throws SQLException, IOException {
            execute(db, LabDatabase.sql("indexes/" + (create ? "create" : "drop") + "_group_" + group + ".sql"));
        }
    }

    private record Output(Path path, Csv dataset, Csv parameters, Csv order, Csv measurements, Csv nodes,
                          Csv summary, Csv relations, Csv indexes) {
        String runId() { return path.getFileName().toString(); }
    }

    private record Sample(String file, double planningMs, double executionMs, long hits, long reads) {}

    private QueryBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException("Expected SCALE SEED BASE_DATE OUTPUT_ROOT KEEP_DATA");
        }
        String selection = args[0].toUpperCase(Locale.ROOT);
        Scale[] scales = selection.equals("ALL") ? Scale.values() : new Scale[]{Scale.valueOf(selection)};
        long seed = Long.parseLong(args[1]);
        LocalDate date = LocalDate.parse(args[2]);
        boolean keepData = Boolean.parseBoolean(args[4]);
        String stamp = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now());
        Path path = Files.createTempDirectory(Files.createDirectories(Path.of(args[3])), stamp + "-");
        System.out.println("Phase 4 output: " + path.toAbsolutePath());
        try (var db = LabDatabase.connect();
             var dataset = new Csv(path, "dataset-summary.csv",
                     "run_id,scale,seed,base_date,schema,students,administrators,courses,registration_periods,applications,"
                             + "pending,confirmed,rejected,dropped,students_with_applications,empty_courses,min_course_applications,"
                             + "median_course_applications,p95_course_applications,max_course_applications,generation_ms,"
                             + "idx0_heap_bytes,idx0_index_bytes,idx0_total_bytes,sha256,"
                             + "i1_violations,i2_violations,i3_violations,i4_violations,i5_field_violations,i6_field_violations");
             var params = new Csv(path, "query-parameters.csv",
                     "run_id,scale,seed,base_date,query_id,parameter_case,parameters,result_rows,result_sha256,scalar_value");
             var order = new Csv(path, "index-order.csv", "run_id,scale,seed,execution_order,index_configuration");
             var measurements = new Csv(path, "query-measurements.csv",
                     "run_id,scale,seed,index_configuration,query_id,parameter_case,iteration,measurement_order,measurement_set,"
                             + "planning_time_ms,execution_time_ms,shared_hit_blocks,shared_read_blocks,result_rows,plan_file");
             var nodes = new Csv(path, "plan-nodes.csv",
                     "plan_file,node_path,node_type,relation,index_name,join_type,aggregate_strategy,sort_method,"
                             + "estimated_rows,actual_rows,actual_loops,shared_hit_blocks,shared_read_blocks,"
                             + "rows_removed_by_filter,rows_removed_by_index_recheck");
             var summary = new Csv(path, "query-summary.csv",
                     "run_id,scale,seed,index_configuration,query_id,parameter_case,measurements,additional_measurements,"
                             + "median_execution_ms,mean_execution_ms,min_execution_ms,max_execution_ms,iqr_execution_ms,"
                             + "median_planning_ms,median_shared_hit_blocks,median_shared_read_blocks,result_rows,"
                             + "result_sha256,speedup_vs_idx0,additional_median_ms,representative_plan");
             var relations = new Csv(path, "relation-sizes.csv",
                     "run_id,scale,index_configuration,relation,table_bytes,index_bytes,total_relation_bytes");
             var indexes = new Csv(path, "index-sizes.csv", "run_id,scale,index_configuration,relation,index_name,bytes")) {
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            execute(db, "SET TIME ZONE 'UTC'; SET DateStyle TO 'ISO, YMD'");
            environment(db, path);
            var out = new Output(path, dataset, params, order, measurements, nodes, summary, relations, indexes);
            for (var scale : scales) runScale(db, scale, seed, date, keepData, out);
        }
        BenchmarkCharts.export(path);
        System.out.println("Phase 4 completed: " + path.toAbsolutePath());
    }

    private static void runScale(Connection db, Scale scale, long seed, LocalDate date, boolean keepData, Output out)
            throws Exception {
        String schema = "cg_phase4_" + scale.name().toLowerCase(Locale.ROOT) + "_"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (var scope = new ExperimentSchema(db, schema)) {
            db.setSchema(schema);
            long started = System.nanoTime();
            try {
                db.setAutoCommit(false);
                execute(db, LabDatabase.sql("schema/001_schema.sql"));
                SyntheticData.load(db, scale, seed, date);
                db.commit();
            } catch (Exception failure) {
                db.rollback();
                throw failure;
            } finally {
                db.setAutoCommit(true);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            execute(db, "VACUUM (ANALYZE) users, registration_periods, courses, course_applications");

            var counts = DatasetAudit.counts(db);
            var distribution = DatasetAudit.distribution(db);
            var checks = DatasetAudit.validate(db, scale, counts, distribution);
            String digest = DatasetAudit.fingerprint(db);
            var sizes = DatasetAudit.relations(db);
            out.dataset().row(out.runId(), scale, seed, date, schema, counts.students(), counts.admins(), counts.courses(),
                    counts.periods(), counts.applications(), counts.pending(), counts.confirmed(), counts.rejected(),
                    counts.dropped(), counts.studentsWithApplications(), distribution.emptyCourses(), distribution.min(),
                    distribution.median(), distribution.p95(), distribution.max(), elapsedMs,
                    sizes.stream().mapToLong(DatasetAudit.Relation::heapBytes).sum(),
                    sizes.stream().mapToLong(DatasetAudit.Relation::indexBytes).sum(),
                    sizes.stream().mapToLong(DatasetAudit.Relation::totalBytes).sum(), digest,
                    checks.capacity(), checks.timetable(), checks.credits(), checks.activeUnique(), checks.window(),
                    checks.decisionFields());
            System.out.printf("%s %s %,d applications loaded in %d ms; sha256=%s%n",
                    scale, schema, counts.applications(), elapsedMs, digest);

            var cases = QueryWorkload.scenarios(db, scale);
            var baselineResults = new HashMap<QueryWorkload.Scenario, QueryWorkload.Result>();
            var baselineTimes = new HashMap<QueryWorkload.Scenario, Double>();
            var previous = IndexConfig.IDX0;
            for (var config : IndexConfig.values()) {
                config.switchFrom(db, previous);
                previous = config;
                out.order().row(out.runId(), scale, seed, config.ordinal() + 1, config);
                recordSizes(db, out, scale, config);
                runConfiguration(db, scale, seed, date, config, cases, baselineResults, baselineTimes, out);
            }
            if (scale == Scale.LARGE) {
                IndexConfig.IDX2.switchFrom(db, previous);
                previous = IndexConfig.IDX2;
                supplementalPlans(db, cases, out.path());
            }
            if (keepData) {
                IndexConfig.IDX0.switchFrom(db, previous);
                scope.keep = true;
                System.out.println("Retained IDX0 schema: " + schema);
            }
        }
    }

    private static void runConfiguration(Connection db, Scale scale, long seed, LocalDate date, IndexConfig config,
                                         List<QueryWorkload.Scenario> cases,
                                         Map<QueryWorkload.Scenario, QueryWorkload.Result> baselineResults,
                                         Map<QueryWorkload.Scenario, Double> baselineTimes, Output out) throws Exception {
        String planDir = "plans/" + scale + "/" + config;
        Files.createDirectories(out.path().resolve(planDir));
        Map<QueryWorkload.Scenario, List<Sample>> samples = new HashMap<>();
        for (var scenario : cases) {
            var actual = QueryWorkload.select(db, scenario);
            if (config == IndexConfig.IDX0) {
                validateScenario(scenario, actual, scale);
                baselineResults.put(scenario, actual);
                out.parameters().row(out.runId(), scale, seed, date, scenario.query(), scenario.name(),
                        scenario.parameters(), actual.rows(), actual.sha256(), actual.scalar());
            } else if (!actual.equals(baselineResults.get(scenario))) {
                throw new IllegalStateException(scale + " " + config + " result changed for " + scenario.query()
                        + "/" + scenario.name() + ": " + actual + " versus " + baselineResults.get(scenario));
            }
            samples.put(scenario, new ArrayList<>());
        }
        int position = 0;
        for (int iteration = 1 - WARMUPS; iteration <= MEASUREMENTS; iteration++) {
            for (var scenario : shuffled(cases, scale, seed, iteration)) {
                if (iteration <= 0) {
                    ExecutionPlan.measure(db, scenario);
                } else {
                    samples.get(scenario).add(measure(db, scale, seed, config, scenario, baselineResults.get(scenario),
                            out, planDir, iteration, ++position, "primary"));
                }
            }
        }
        var highVariance = cases.stream().filter(scenario -> variable(samples.get(scenario))).toList();
        Map<QueryWorkload.Scenario, List<Sample>> extra = new HashMap<>();
        for (var scenario : highVariance) extra.put(scenario, new ArrayList<>());
        if (!highVariance.isEmpty()) {
            for (int iteration = MEASUREMENTS + 1; iteration <= 2 * MEASUREMENTS; iteration++) {
                for (var scenario : shuffled(highVariance, scale, seed, iteration)) {
                    extra.get(scenario).add(measure(db, scale, seed, config, scenario, baselineResults.get(scenario),
                            out, planDir, iteration, ++position, "additional"));
                }
            }
        }
        for (var scenario : cases) {
            var primary = samples.get(scenario);
            double[] times = sorted(primary, Sample::executionMs);
            double median = quantile(times, 0.5);
            if (config == IndexConfig.IDX0) baselineTimes.put(scenario, median);
            var representative = primary.stream().min(Comparator.comparingDouble(s -> Math.abs(s.executionMs() - median)))
                    .orElseThrow();
            var plan = ExecutionPlan.parse(Files.readString(out.path().resolve(representative.file())));
            Files.writeString(out.path().resolve(planDir + "/" + scenario.query() + "-" + scenario.name() + "-median.txt"),
                    "Measured plan: " + representative.file() + "\n" + plan.readable());
            var additional = extra.getOrDefault(scenario, List.of());
            var result = baselineResults.get(scenario);
            out.summary().row(out.runId(), scale, seed, config, scenario.query(), scenario.name(), primary.size(),
                    additional.size(), median, java.util.Arrays.stream(times).average().orElseThrow(), times[0],
                    times[times.length - 1], iqr(times), quantile(sorted(primary, Sample::planningMs), 0.5),
                    quantile(sorted(primary, Sample::hits), 0.5), quantile(sorted(primary, Sample::reads), 0.5),
                    result.rows(), result.sha256(), baselineTimes.get(scenario) / median,
                    additional.isEmpty() ? null : quantile(sorted(additional, Sample::executionMs), 0.5),
                    representative.file());
        }
        System.out.printf("%s %s: %d scenarios, %d primary and %d additional plans%n",
                scale, config, cases.size(), cases.size() * MEASUREMENTS, highVariance.size() * MEASUREMENTS);
    }

    private static Sample measure(Connection db, Scale scale, long seed, IndexConfig config, QueryWorkload.Scenario scenario,
                                  QueryWorkload.Result result, Output out, String planDir, int iteration, int position, String set)
            throws SQLException, IOException {
        var plan = ExecutionPlan.measure(db, scenario);
        String file = planDir + "/" + scenario.query() + "-" + scenario.name() + "-" + iteration + ".json";
        plan.save(out.path().resolve(file));
        plan.writeNodes(out.nodes(), file);
        out.measurements().row(out.runId(), scale, seed, config, scenario.query(), scenario.name(), iteration, position, set,
                plan.planningMs(), plan.executionMs(), plan.hits(), plan.reads(), result.rows(), file);
        return new Sample(file, plan.planningMs(), plan.executionMs(), plan.hits(), plan.reads());
    }

    private static void validateScenario(QueryWorkload.Scenario scenario, QueryWorkload.Result actual, Scale scale) {
        if (scenario.query() == QueryWorkload.Query.Q1
                && !Boolean.toString(scenario.name().equals("conflict")).equals(actual.scalar())) {
            throw new IllegalStateException(scale + " " + scenario.name() + " query returned " + actual.scalar());
        }
    }

    private static List<QueryWorkload.Scenario> shuffled(List<QueryWorkload.Scenario> cases, Scale scale,
                                                        long seed, int iteration) {
        var shuffled = new ArrayList<>(cases);
        Collections.shuffle(shuffled, new Random(seed ^ ((scale.ordinal() + 1L) << 32) ^ (1_009L * iteration)));
        return shuffled;
    }

    private static double[] sorted(List<Sample> samples, ToDoubleFunction<Sample> value) {
        return samples.stream().mapToDouble(value).sorted().toArray();
    }

    private static double quantile(double[] sorted, double proportion) {
        double position = (sorted.length - 1) * proportion;
        int lower = (int) position;
        return sorted[lower] + (position - lower) * (sorted[(int) Math.ceil(position)] - sorted[lower]);
    }

    private static double iqr(double[] sorted) {
        return quantile(sorted, 0.75) - quantile(sorted, 0.25);
    }

    private static boolean variable(List<Sample> measurements) {
        var times = sorted(measurements, Sample::executionMs);
        double median = quantile(times, 0.5);
        return median >= 0.25 && iqr(times) / median >= 0.35;
    }

    private static void recordSizes(Connection db, Output out, Scale scale, IndexConfig config) throws Exception {
        for (var table : DatasetAudit.relations(db)) {
            out.relations().row(out.runId(), scale, config, table.table(), table.heapBytes(), table.indexBytes(),
                    table.totalBytes());
        }
        for (var index : DatasetAudit.indexes(db)) {
            out.indexes().row(out.runId(), scale, config, index.table(), index.name(), index.bytes());
        }
    }

    private static void supplementalPlans(Connection db, List<QueryWorkload.Scenario> cases, Path output) throws Exception {
        var scenario = cases.stream().filter(s -> s.query() == QueryWorkload.Query.Q3 && s.name().equals("typical"))
                .findFirst().orElseThrow();
        String sql = scenario.sql().replace("?", "$1").replace("'Pending'", "$2");
        String course = LabDatabase.list(db, "SELECT quote_literal(?::varchar)", row -> row.getString(1),
                scenario.args()[0]).getFirst();
        Path folder = Files.createDirectories(output.resolve("plans/supplement"));
        try {
            db.setAutoCommit(false);
            execute(db, "PREPARE phase4_pending(varchar, varchar) AS\n" + sql);
            for (String mode : new String[]{"force_custom_plan", "force_generic_plan"}) {
                execute(db, "SET LOCAL plan_cache_mode = " + mode);
                String json = LabDatabase.list(db, "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) "
                        + "EXECUTE phase4_pending(" + course + ", 'Pending')", row -> row.getString(1)).getFirst();
                var plan = ExecutionPlan.parse(json);
                plan.save(folder.resolve(mode + ".json"));
                Files.writeString(folder.resolve(mode + ".txt"), mode + ", status bound as Pending, course "
                        + scenario.args()[0] + "\n" + plan.readable());
            }
            String plans = LabDatabase.list(db, """
                    SELECT custom_plans || '|' || generic_plans FROM pg_prepared_statements WHERE name = 'phase4_pending'
                    """, row -> row.getString(1)).getFirst();
            if (!plans.equals("1|1")) throw new IllegalStateException("Unexpected custom|generic plan counts: " + plans);
            Files.writeString(folder.resolve("prepare-counts.txt"), "custom_plans=1\ngeneric_plans=1\n");
            execute(db, "DEALLOCATE phase4_pending");
            db.commit();
        } catch (Exception failure) {
            db.rollback();
            throw failure;
        } finally {
            db.setAutoCommit(true);
        }
    }

    private static void environment(Connection db, Path output) throws Exception {
        var os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        try (var csv = new Csv(output, "environment.csv", "setting,value")) {
            csv.row("java", System.getProperty("java.runtime.version"));
            csv.row("pgjdbc", db.getMetaData().getDriverVersion());
            csv.row("prepareThreshold", db.unwrap(org.postgresql.PGConnection.class).getPrepareThreshold());
            csv.row("os", os.getName() + " " + os.getVersion() + " " + os.getArch());
            csv.row("logical_processors", os.getAvailableProcessors());
            csv.row("physical_memory_bytes", os.getTotalMemorySize());
            csv.row("processor", System.getenv().getOrDefault("PHASE4_CPU", System.getenv("PROCESSOR_IDENTIFIER")));
            csv.row("postgresql", db.getMetaData().getDatabaseProductVersion());
            csv.row("warmups", WARMUPS);
            csv.row("primary_measurements", MEASUREMENTS);
            for (var setting : LabDatabase.list(db, """
                    SELECT name, concat_ws(' ', setting, unit) FROM pg_settings
                    WHERE name IN ('shared_buffers', 'effective_cache_size', 'work_mem', 'maintenance_work_mem',
                        'default_statistics_target', 'random_page_cost', 'seq_page_cost', 'cpu_tuple_cost',
                        'cpu_index_tuple_cost', 'max_parallel_workers', 'max_parallel_workers_per_gather',
                        'parallel_setup_cost', 'parallel_tuple_cost', 'jit', 'jit_above_cost', 'plan_cache_mode',
                        'track_io_timing', 'enable_seqscan', 'enable_indexscan', 'enable_indexonlyscan',
                        'enable_bitmapscan', 'server_encoding', 'lc_collate', 'autovacuum', 'TimeZone',
                        'block_size', 'transaction_isolation', 'server_version')
                    ORDER BY name
                    """, row -> new String[]{row.getString(1), row.getString(2)})) {
                csv.row(setting[0], setting[1]);
            }
        }
    }

    private static final class ExperimentSchema implements AutoCloseable {
        private final Connection db;
        private final String name;
        private boolean keep;

        ExperimentSchema(Connection db, String name) throws SQLException {
            this.db = db;
            this.name = name;
            execute(db, "CREATE SCHEMA " + name);
        }

        @Override
        public void close() throws SQLException {
            if (!keep) execute(db, "DROP SCHEMA " + name + " CASCADE");
            db.setSchema(null);
        }
    }
}
