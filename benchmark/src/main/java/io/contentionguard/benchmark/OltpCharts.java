package io.contentionguard.benchmark;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.contentionguard.server.transaction.JdbcTransactions.Strategy;
import io.contentionguard.benchmark.OltpWorkload.Workload;

final class OltpCharts {
    private static final String[] COLORS = {"#29679a", "#b55528", "#7456a6", "#137e62"};
    private static final int WIDTH = 880;
    private static final int L = 85;
    private static final int R = 842;

    record Point(double min, double median, double max) {
        static Point of(List<Double> values) {
            var sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            int n = sorted.length;
            return new Point(sorted[0], (sorted[(n - 1) / 2] + sorted[n / 2]) / 2, sorted[n - 1]);
        }
    }

    record Series(String name, String color, List<Point> points) {}

    private final Map<String, Integer> columns = new HashMap<>();
    private final Map<OltpBenchmark.Condition, List<double[]>> results = new LinkedHashMap<>();

    OltpCharts(Path summary) throws IOException {
        var lines = Files.readAllLines(summary);
        var header = lines.getFirst().split(",");
        for (int i = 0; i < header.length; i++) columns.put(header[i], i);
        for (var line : lines.subList(1, lines.size())) {
            var fields = line.split(",", -1);
            var condition = new OltpBenchmark.Condition(Strategy.valueOf(fields[columns.get("strategy")]),
                    Workload.valueOf(fields[columns.get("workload")]), Integer.parseInt(fields[columns.get("workers")]),
                    Double.parseDouble(fields[columns.get("theta")]));
            var values = new double[header.length];
            for (int i = columns.get("requests"); i <= columns.get("read_p99_ms"); i++) {
                values[i] = Double.parseDouble(fields[i]);
            }
            if (!fields[columns.get("snapshot")].equals("PASS") || !fields[columns.get("effects")].equals("PASS")
                    || !fields[columns.get("conservation")].equals("PASS")) {
                throw new IllegalStateException("Unverified line " + fields[0]);
            }
            results.computeIfAbsent(condition, ignored -> new ArrayList<>()).add(values);
        }
    }

    void report(Path output) throws IOException {
        var charts = Files.createDirectory(output.resolve("charts"));
        try (var csv = new Csv(output, "strategy-comparison.csv", "strategy,workload,workers,theta,repeats,metric,median,min,max")) {
            for (var entry : results.entrySet()) {
                var condition = entry.getKey();
                for (var key : List.of("request_tps", "write_goodput", "read_tps", "write_tps", "all_p50_ms", "all_p95_ms",
                        "all_p99_ms", "write_p99_ms", "read_p99_ms", "retry_rate", "retry_amplification", "occ_conflicts",
                        "ssi_failures", "deadlocks", "queue_mean_ms", "queue_p95_ms", "queue_max_waiting", "db_mean_ms",
                        "lock_mean_ms", "connection_mean_ms", "routing_mean_ms", "business_rejects", "tech_failures")) {
                    var sample = point(condition, key);
                    csv.row(condition.strategy(), condition.workload(), condition.workers(), condition.theta(),
                            entry.getValue().size(), key, sample.median(), sample.min(), sample.max());
                }
            }
        }

        var workers = List.of(1, 4, 8, 16, 32, 64);
        var labels = workers.stream().map(String::valueOf).toList();
        for (int i = 0; i < 3; i++) {
            String metric = List.of("request_tps", "write_goodput", "all_p99_ms").get(i);
            String title = List.of("Request throughput", "Write goodput", "End-to-end P99 latency").get(i);
            String unit = i == 2 ? "Milliseconds" : "Operations per second";
            var chart = canvas(title, "W1 hot course approval • θ = 1.2 • Median and run-level min–max", 460);
            panel(chart, unit, labels, "Closed-loop workers", 116, 250,
                    strategies(workers.size(), (strategy, x) -> point(
                            new OltpBenchmark.Condition(strategy, Workload.W1, workers.get(x), 1.2), metric)), 1);
            write(charts.resolve((i + 1) + "-" + metric + ".svg"), chart);
        }

        var theta = List.of(0.0, 0.8, 1.2);
        var sensitivity = canvas("Contention and retry rate", "W1 hot course approval • 32 workers • Retried logical writes / eligible writes", 460);
        panel(sensitivity, "Requests retried (%)", theta.stream().map(String::valueOf).toList(), "Zipf θ", 116, 250,
                strategies(theta.size(), (strategy, x) -> point(
                        new OltpBenchmark.Condition(strategy, Workload.W1, 32, theta.get(x)), "retry_rate")), 100);
        write(charts.resolve("4-theta-retry-rate.svg"), sensitivity);

        var kinds = List.of(Workload.W1, Workload.W2, Workload.W3, Workload.W4);
        var workloads = kinds.stream().map(Enum::name).toList();
        var workload = canvas("Workload sensitivity by strategy", "32 workers • θ = 1.2 • Median and run-level min–max", 730);
        panel(workload, "Requests / second", workloads, "", 116, 218,
                strategies(kinds.size(), (strategy, x) -> point(
                        new OltpBenchmark.Condition(strategy, kinds.get(x), 32, 1.2), "request_tps")), 1);
        panel(workload, "Committed writes / second", workloads, "Workload", 428, 218,
                strategies(kinds.size(), (strategy, x) -> point(
                        new OltpBenchmark.Condition(strategy, kinds.get(x), 32, 1.2), "write_goodput")), 1);
        write(charts.resolve("5-workload-sensitivity.svg"), workload);

        var timings = canvas("B4 queue and database time", "W1 hot course approval • θ = 1.2 • Run means with median and range across runs", 460);
        panel(timings, "Milliseconds", labels, "Closed-loop workers", 116, 250,
                List.of(timing("Queue wait", COLORS[0], workers, "queue_mean_ms"),
                        timing("Database attempt", COLORS[2], workers, "db_mean_ms")), 1);
        write(charts.resolve("6-b4-queue-vs-database.svg"), timings);

        var failures = canvas("Business rejection and technical failure", "32 workers • θ = 1.2 • Separate scales per panel", 730);
        panel(failures, "Business rejections / run", workloads, "", 116, 218,
                strategies(kinds.size(), (strategy, x) -> point(
                        new OltpBenchmark.Condition(strategy, kinds.get(x), 32, 1.2), "business_rejects")), 1);
        panel(failures, "Technical failures / run", workloads, "Workload", 428, 218,
                strategies(kinds.size(), (strategy, x) -> point(
                        new OltpBenchmark.Condition(strategy, kinds.get(x), 32, 1.2), "tech_failures")), 1);
        write(charts.resolve("7-rejection-and-failure.svg"), failures);
    }

    private Series timing(String name, String color, List<Integer> workers, String metric) {
        return new Series(name, color, workers.stream().map(w -> point(
                new OltpBenchmark.Condition(Strategy.B4, Workload.W1, w, 1.2), metric)).toList());
    }

    @FunctionalInterface
    private interface Points { Point at(Strategy strategy, int x); }

    private static List<Series> strategies(int size, Points points) {
        var series = new ArrayList<Series>();
        for (var strategy : Strategy.BASELINES) {
            var values = new ArrayList<Point>();
            for (int i = 0; i < size; i++) values.add(points.at(strategy, i));
            series.add(new Series(strategy.name(), COLORS[strategy.ordinal()], values));
        }
        return series;
    }

    private Point point(OltpBenchmark.Condition condition, String lookup) {
        return Point.of(results.get(condition).stream().map(row -> row[columns.get(lookup)]).toList());
    }

    static StringBuilder canvas(String title, String subtitle, int height) {
        return new StringBuilder("""
                <svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" viewBox="0 0 %d %d" role="img">
                  <title>%s</title><desc>%s</desc>
                  <style>text{font-family:'Segoe UI',sans-serif;fill:#15253a} .tick{font-size:13px} .axis{font-size:13px;font-weight:600}</style>
                  <rect width="100%%" height="100%%" fill="#fff"/>
                  <text x="42" y="44" font-size="26" font-weight="700">%s</text>
                  <text x="42" y="69" font-size="14">%s</text>
                """.formatted(WIDTH, height, WIDTH, height, title, subtitle, title, subtitle));
    }

    static void panel(StringBuilder svg, String unit, List<String> labels, String xLabel, int top, int height,
                              List<Series> series, double factor) {
        int bottom = top + height;
        double max = Math.max(1, series.stream().flatMap(s -> s.points().stream()).mapToDouble(Point::max).max().orElseThrow() * factor);
        double magnitude = Math.pow(10, Math.floor(Math.log10(max / 5)));
        double step = Math.ceil(max / 5 / magnitude) * magnitude;
        double ceiling = step * 5;
        svg.append("<text class=\"axis\" x=\"85\" y=\"").append(top - 10).append("\">").append(unit).append("</text>\n");
        for (int i = 0; i <= 5; i++) {
            double tick = step * i;
            double y = bottom - (double) height * i / 5;
            svg.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" x2=\"%d\" y1=\"%.2f\" y2=\"%.2f\" stroke=\"#d7e1ea\"/>"
                            + "<text class=\"tick\" x=\"%d\" y=\"%.2f\" text-anchor=\"end\">%s</text>%n",
                    L, R, y, y, L - 9, y + 4, tick < 10 && tick % 1 != 0 ? String.format(Locale.ROOT, "%.2f", tick)
                            : String.format(Locale.ROOT, "%.0f", tick)));
        }
        double interval = (R - L - 60.0) / (labels.size() - 1);
        for (int i = 0; i < labels.size(); i++) {
            svg.append(String.format(Locale.ROOT, "<text class=\"tick\" x=\"%.2f\" y=\"%d\" text-anchor=\"middle\">%s</text>%n",
                    L + 30 + i * interval, bottom + 22, labels.get(i)));
        }
        svg.append(String.format(Locale.ROOT, "<text class=\"axis\" x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%s</text>%n",
                (L + R) / 2.0, bottom + 44, xLabel));
        for (int s = 0; s < series.size(); s++) {
            var item = series.get(s);
            var path = new StringBuilder();
            double offset = (s - (series.size() - 1) / 2.0) * 7;
            for (int i = 0; i < labels.size(); i++) {
                var point = item.points().get(i);
                double x = L + 30 + i * interval + offset;
                double low = bottom - height * point.min() * factor / ceiling;
                double high = bottom - height * point.max() * factor / ceiling;
                double y = bottom - height * point.median() * factor / ceiling;
                path.append(String.format(Locale.ROOT, "%s%.2f %.2f ", i == 0 ? "M" : "L", x, y));
                svg.append(String.format(Locale.ROOT,
                        "<path d=\"M%.2f %.2f H%.2f M%.2f %.2f V%.2f M%.2f %.2f H%.2f\" fill=\"none\" opacity=\".5\" stroke=\"%s\"/>%n"
                                + "<circle cx=\"%.2f\" cy=\"%.2f\" r=\"4\" fill=\"%s\"/>%n",
                        x - 3, low, x + 3, x, low, high, x - 3, high, x + 3, item.color(), x, y, item.color()));
            }
            svg.append("<path d=\"").append(path).append("\" fill=\"none\" stroke-width=\"2\" stroke=\"")
                    .append(item.color()).append("\"/>\n");
            int legend = 92 + (series.size() == 2 ? 162 : 105) * s;
            svg.append(String.format(Locale.ROOT,
                    "<circle cx=\"%d\" cy=\"%d\" r=\"5\" fill=\"%s\"/><text class=\"tick\" x=\"%d\" y=\"%d\">%s</text>%n",
                    legend, bottom + 70, item.color(), legend + 12, bottom + 75, item.name()));
        }
    }

    static void write(Path path, StringBuilder content) throws IOException {
        Files.writeString(path, content.append("</svg>\n").toString());
    }
}
