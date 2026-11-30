package io.contentionguard.benchmark;

import io.contentionguard.benchmark.OltpCharts.Point;
import io.contentionguard.benchmark.OltpCharts.Series;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static io.contentionguard.benchmark.OltpCharts.*;

public final class OltpBatchCharts {
    private static final List<String> STRATEGIES = List.of("B1", "B2", "B3", "B4", "P1-Fixed", "P1-Adaptive");
    private static final List<String> ABLATION = List.of("B1", "B4", "P1-Fixed", "P1-Adaptive");
    private static final List<String> P1 = ABLATION.subList(2, 4);
    private static final List<Integer> WORKERS = List.of(1, 4, 8, 16, 32, 64);
    private static final List<Double> THETAS = List.of(0.0, .8, 1.2);
    private static final List<String> WORKLOADS = List.of("W1", "W2", "W3", "W4");
    private static final List<String> METRICS = List.of("request_tps", "write_goodput", "read_tps", "all_p50_ms",
            "all_p95_ms", "all_p99_ms", "write_p99_ms", "read_p99_ms", "write_commits", "write_attempts",
            "committed_write_tx", "confirmed_rollbacks", "batch_mean", "batch_p95", "batch_p99", "batch_max",
            "batch_amortization", "course_locks", "student_locks", "connection_acquisitions", "routing_connections",
            "batch_execution_mean_ms", "queue_mean_ms", "queue_p95_ms", "db_mean_ms", "lock_mean_ms", "business_rejects",
            "tech_failures", "batch_failures", "deadlocks", "retry_exhausted");
    private static final String[] COLORS = {"#286498", "#b65325", "#7857a7", "#137b62", "#a73968", "#8a690d"};

    private record Row(Map<String, Integer> columns, String[] values) {
        String at(String key) { return values[columns.get(key)]; }
        int number(String key) { return Integer.parseInt(at(key)); }
        double decimal(String key) { return Double.parseDouble(at(key)); }
    }

    private record Shape(String workload, int workers, double theta) {
        boolean matches(Row row) {
            return row.at("workload").equals(workload) && row.number("workers") == workers && row.decimal("theta") == theta;
        }
    }

    private OltpBatchCharts() {}

    public static void main(String[] args) throws IOException {
        var formal = Path.of(args[0], "raw");
        var fixed = Path.of(args[1], "raw");
        var dynamic = Path.of(args[2], "raw");
        var output = Path.of(args[3]);
        var main = read(formal.resolve("benchmark-summary.csv"));
        var pilot = read(fixed.resolve("batch-pilot.csv"));
        var phases = read(dynamic.resolve("dynamic-hotspot.csv"));
        var histogram = read(formal.resolve("batch-distribution.csv"));
        var figures = Files.createDirectories(output.resolve("charts"));
        var results = Files.createDirectories(output.resolve("results"));
        verify(main);
        verify(pilot);
        writeComparisons(main, results);

        var scale = WORKERS.stream().map(w -> new Shape("W1", w, 1.2)).toList();
        String scaleDetail = "W1 • θ 1.2 • median with min–max across three runs";
        var workerLabels = WORKERS.stream().map(String::valueOf).toList();
        line(figures.resolve("01-concurrency-goodput.svg"), "Goodput over concurrency", scaleDetail, "Commits / second",
                "Workers", workerLabels, standard(main, STRATEGIES, scale, "write_goodput"));
        line(figures.resolve("02-concurrency-p99.svg"), "Tail latency over concurrency", scaleDetail, "Request P99 (ms)",
                "Workers", workerLabels, standard(main, STRATEGIES, scale, "all_p99_ms"));
        var skews = THETAS.stream().map(t -> new Shape("W1", 32, t)).toList();
        line(figures.resolve("03-zipf-goodput.svg"), "Goodput over contention", "W1 • 32 workers • three runs per point",
                "Commits / second", "Zipf θ", THETAS.stream().map(String::valueOf).toList(),
                standard(main, STRATEGIES, skews, "write_goodput"));

        pilotFigure(figures, pilot);
        var loads = WORKLOADS.stream().map(w -> new Shape(w, 32, 1.2)).toList();
        line(figures.resolve("05-physical-transactions.svg"), "Physical write transactions by workload",
                "32 workers • θ 1.2 • 1,500 logical requests per run", "Physical attempts / run", "Workload",
                WORKLOADS, standard(main, STRATEGIES, loads, "write_attempts"));

        int maximum = main.stream().filter(row -> P1.contains(row.at("strategy")))
                .mapToInt(row -> row.number("batch_limit")).max().orElseThrow();
        var sizes = java.util.stream.IntStream.rangeClosed(1, maximum).boxed().toList();
        var sizeSeries = series(P1, sizes, (strategy, size) -> Point.of(
                subset(main, strategy, new Shape("W1", 32, 1.2)).stream().map(run -> {
                    long count = histogram.stream().filter(h -> h.at("run_id").equals(run.at("run_id"))
                            && h.number("batch_size") == size).mapToLong(h -> h.number("physical_transactions")).sum();
                    return 100.0 * count / run.number("write_attempts");
                }).toList()));
        line(figures.resolve("06-actual-batch-size.svg"), "Actual batch-size distribution",
                "W1 • 32 workers • θ 1.2 • one point per phase-7 run before aggregation", "Physical attempts (%)",
                "Logical writes in one batch", sizes.stream().map(String::valueOf).toList(), sizeSeries);
        line(figures.resolve("07-workload-goodput.svg"), "Goodput across static workloads",
                "32 workers • θ 1.2 • three runs per point", "Commits / second", "Workload", WORKLOADS,
                standard(main, STRATEGIES, loads, "write_goodput"));

        var epochs = List.of(1, 2, 3);
        dual(figures.resolve("08-dynamic-hotspot.svg"), "Dynamic hotspot migration", "W5 • 32 workers • three runs per point",
                List.of("Uniform", "Course 0000 hot", "Course 0024 hot"), "Workload phase",
                "Commits / second", series(ABLATION, epochs, (s, e) -> epoch(phases, s, e, "goodput")),
                "Mean physical batch size", series(ABLATION, epochs, (s, e) -> epoch(phases, s, e, "mean_batch")));
        var ablations = List.of(new Shape("W1", 32, 0), new Shape("W1", 32, 1.2), new Shape("W2", 32, 1.2),
                new Shape("W4", 32, 1.2));
        dual(figures.resolve("09-ablation.svg"), "Queueing, batching and adaptive sizing", "32 workers • median and run-level min–max",
                List.of("W1 uniform", "W1 hot", "W2 student hotspot", "W4 mixed"), "Workload",
                "Commits / second", standard(main, ABLATION, ablations, "write_goodput"),
                "Request P99 (ms)", standard(main, ABLATION, ablations, "all_p99_ms"));
    }

    private static void writeComparisons(List<Row> main, Path results) throws IOException {
        var shapes = main.stream().map(row -> new Shape(row.at("workload"), row.number("workers"), row.decimal("theta")))
                .distinct().toList();
        if (shapes.size() != 11) throw new IllegalStateException("Expected all 11 distinct Phase 7 workload configurations");
        try (var metrics = new Csv(results, "strategy-comparison.csv", "strategy,workload,workers,theta,repeats,metric,median,min,max");
             var ablation = new Csv(results, "ablation.csv", "strategy,workload,workers,theta,write_commit_median,b1_write_commit_median,"
                     + "b4_write_commit_median,goodput_pct_vs_b1,goodput_pct_vs_b4,p99_pct_vs_b1,p99_pct_vs_b4,"
                     + "attempts_pct_reduction_vs_b4,mean_batch,amortization,tech_failures_median")) {
            for (var shape : shapes) {
                for (String strategy : STRATEGIES) {
                    var group = subset(main, strategy, shape);
                    if (group.size() < 3 || group.stream().map(row -> row.at("repeat")).distinct().count() != group.size()) {
                        throw new IllegalStateException("Missing formal repetitions " + strategy + " " + shape);
                    }
                    for (String label : METRICS) {
                        var p = metric(group, label);
                        metrics.row(strategy, shape.workload(), shape.workers(), shape.theta(), group.size(), label,
                                p.median(), p.min(), p.max());
                    }
                }
                var b1 = subset(main, "B1", shape);
                var b4 = subset(main, "B4", shape);
                for (String strategy : P1) {
                    var group = subset(main, strategy, shape);
                    ablation.row(strategy, shape.workload(), shape.workers(), shape.theta(), metric(group, "write_commits").median(),
                            metric(b1, "write_commits").median(), metric(b4, "write_commits").median(),
                            delta(group, b1, "write_goodput"), delta(group, b4, "write_goodput"),
                            delta(group, b1, "all_p99_ms"), delta(group, b4, "all_p99_ms"),
                            -delta(group, b4, "write_attempts"), metric(group, "batch_mean").median(),
                            metric(group, "batch_amortization").median(), metric(group, "tech_failures").median());
                }
            }
        }
    }

    private static double delta(List<Row> rows, List<Row> control, String metric) {
        return 100 * (metric(rows, metric).median() / metric(control, metric).median() - 1);
    }

    private static void pilotFigure(Path figures, List<Row> pilot) throws IOException {
        var shapes = WORKERS.subList(3, 6).stream().flatMap(w -> List.of(new Shape("W1", w, .8), new Shape("W1", w, 1.2)).stream()).toList();
        var limits = List.of(1, 2, 4, 8, 16);
        dual(figures.resolve("04-fixed-limit-pilot.svg"), "Fixed limit pilot",
                "W1 • seed 43 • one measured run per point", limits.stream().map(String::valueOf).toList(),
                "Maximum batch size", "Commits / second", pilotSeries(pilot, shapes, limits, "write_goodput"),
                "Request P99 (ms)", pilotSeries(pilot, shapes, limits, "all_p99_ms"));
    }

    private static List<Series> pilotSeries(List<Row> pilot, List<Shape> shapes, List<Integer> limits, String column) {
        return series(shapes.stream().map(s -> s.workers() + "w θ" + s.theta()).toList(), limits, (label, limit) -> {
            var shape = shapes.stream().filter(s -> label.equals(s.workers() + "w θ" + s.theta())).findFirst().orElseThrow();
            return metric(subset(pilot, "P1-Fixed", shape).stream().filter(row -> row.number("batch_limit") == limit).toList(), column);
        });
    }

    private static List<Row> read(Path csv) throws IOException {
        var lines = Files.readAllLines(csv);
        var header = lines.getFirst().split(",", -1);
        var columns = new TreeMap<String, Integer>();
        for (int i = 0; i < header.length; i++) columns.put(header[i], i);
        return lines.subList(1, lines.size()).stream().map(line -> new Row(columns, line.split(",", -1))).toList();
    }

    private static void verify(List<Row> rows) {
        for (var row : rows) {
            for (String key : List.of("snapshot", "conservation", "effects")) {
                if (!row.at(key).equals("PASS")) throw new IllegalStateException("Unverified run " + row.at("run_id"));
            }
        }
    }

    private static List<Row> subset(List<Row> rows, String strategy, Shape shape) {
        return rows.stream().filter(row -> row.at("strategy").equals(strategy) && shape.matches(row)).toList();
    }

    private static Point metric(List<Row> rows, String key) {
        if (rows.isEmpty()) throw new IllegalArgumentException("No observations for " + key);
        return Point.of(rows.stream().map(row -> row.decimal(key)).toList());
    }

    private static Point epoch(List<Row> rows, String strategy, int epoch, String key) {
        return metric(rows.stream().filter(row -> row.at("strategy").equals(strategy) && row.number("epoch") == epoch).toList(), key);
    }

    private static List<Series> standard(List<Row> rows, List<String> strategies, List<Shape> shapes, String column) {
        return series(strategies, shapes, (strategy, shape) -> metric(subset(rows, strategy, shape), column));
    }

    @FunctionalInterface
    private interface Value<T> { Point at(String name, T x); }

    private static <T> List<Series> series(List<String> names, List<T> points, Value<T> value) {
        return names.stream().map(name -> {
            int index = STRATEGIES.indexOf(name);
            if (index < 0) index = names.indexOf(name);
            return new Series(name, COLORS[index], points.stream().map(p -> value.at(name, p)).toList());
        }).toList();
    }

    private static void line(Path file, String title, String detail, String unit, String x, List<String> labels,
                             List<Series> lines) throws IOException {
        var chart = canvas(title, detail, 460);
        panel(chart, unit, labels, x, 116, 250, lines, 1);
        write(file, chart);
    }

    private static void dual(Path file, String title, String detail, List<String> labels, String x,
                             String topUnit, List<Series> top, String lowerUnit, List<Series> lower) throws IOException {
        var chart = canvas(title, detail, 730);
        panel(chart, topUnit, labels, "", 116, 218, top, 1);
        panel(chart, lowerUnit, labels, x, 428, 218, lower, 1);
        write(file, chart);
    }
}
