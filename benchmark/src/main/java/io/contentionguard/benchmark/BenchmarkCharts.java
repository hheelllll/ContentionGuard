package io.contentionguard.benchmark;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.DoubleUnaryOperator;
import java.util.stream.DoubleStream;

final class BenchmarkCharts {
    private static final List<String> INDEXES = List.of("IDX0", "IDX1", "IDX2", "IDX3");
    private static final List<String> COLORS = List.of("#334155", "#007e87", "#bd541b", "#6150a5");
    private static final List<String> EXAMPLES = List.of("Q1 / conflict", "Q2 / heavy", "Q3 / typical",
            "Q4 / all", "Q5 / typical", "Q6 / hot");

    private record Metric(String scale, String index, String scenario, double time, double speedup) {}
    private record Bars(String label, List<Double> values) {}
    private record Axis(List<Double> ticks, DoubleUnaryOperator transform, double reference, String unit) {}

    private BenchmarkCharts() {
    }

    static void export(Path run) throws IOException {
        var metrics = metrics(run.resolve("query-summary.csv"));
        var scales = List.of(SyntheticData.Scale.values()).stream().map(Enum::name)
                .filter(scale -> metrics.stream().anyMatch(m -> m.scale().equals(scale))).toList();
        String largest = scales.getLast();
        var cases = metrics.stream().filter(m -> m.scale().equals(largest) && m.index().equals("IDX0"))
                .map(Metric::scenario).toList();
        Path out = Files.createDirectories(run.resolve("charts"));

        var timing = cases.stream().map(scenario -> new Bars(scenario, INDEXES.stream()
                .map(index -> metric(metrics, largest, index, scenario).time()).toList())).toList();
        plot(out.resolve("query-times.svg"), "Query execution time by index configuration",
                largest + "  |  All parameter cases  |  Median of 10 primary measurements", timing, INDEXES,
                COLORS, logAxis(timing, false));

        var scaling = EXAMPLES.stream().map(scenario -> new Bars(scenario, scales.stream()
                .map(scale -> metric(metrics, scale, "IDX0", scenario).time()).toList())).toList();
        plot(out.resolve("scale-growth.svg"), "Query execution time as data grows",
                "IDX0  |  One parameter case per query  |  Median of 10 primary measurements", scaling,
                scales, COLORS, logAxis(scaling, false));

        var alternatives = INDEXES.subList(1, INDEXES.size());
        var speed = cases.stream().map(scenario -> new Bars(scenario, alternatives.stream()
                .map(index -> metric(metrics, largest, index, scenario).speedup()).toList())).toList();
        plot(out.resolve("speedup.svg"), "Speedup relative to IDX0",
                largest + "  |  Above 1× is faster  |  Below 1× is slower", speed, alternatives,
                COLORS.subList(1, COLORS.size()), logAxis(speed, true));

        var sizes = indexBytes(run.resolve("index-sizes.csv"));
        var storage = scales.stream().map(scale -> new Bars(scale, INDEXES.stream().map(index ->
                (sizes.get(scale + index) - sizes.get(scale + "IDX0")) / 1_048_576.0).toList())).toList();
        double step = Math.pow(10, Math.floor(Math.log10(values(storage).max().orElseThrow()))) / 2;
        double last = Math.ceil(values(storage).max().orElseThrow() / step) * step;
        var ticks = new ArrayList<Double>();
        for (double tick = 0; tick <= last; tick += step) ticks.add(tick);
        plot(out.resolve("index-storage.svg"), "Extra index space by configuration", "All four tables  |  Relative to IDX0",
                storage, INDEXES, COLORS, new Axis(ticks, value -> value, 0, "MiB"));
    }

    private static List<Metric> metrics(Path path) throws IOException {
        // The summary has only simple identifiers, numbers and relative paths.
        var lines = Files.readAllLines(path);
        var header = List.of(lines.getFirst().split(",", -1));
        return lines.stream().skip(1).map(line -> line.split(",", -1)).map(row ->
                new Metric(row[header.indexOf("scale")], row[header.indexOf("index_configuration")],
                        row[header.indexOf("query_id")] + " / " + row[header.indexOf("parameter_case")],
                        Double.parseDouble(row[header.indexOf("median_execution_ms")]),
                        Double.parseDouble(row[header.indexOf("speedup_vs_idx0")]))).toList();
    }

    private static Map<String, Long> indexBytes(Path path) throws IOException {
        var sizes = new java.util.HashMap<String, Long>();
        for (String line : Files.readAllLines(path).stream().skip(1).toList()) {
            var row = line.split(",", -1);
            sizes.merge(row[1] + row[2], Long.parseLong(row[5]), Long::sum);
        }
        return sizes;
    }

    private static Metric metric(List<Metric> rows, String scale, String index, String scenario) {
        return rows.stream().filter(row -> row.scale().equals(scale) && row.index().equals(index)
                && row.scenario().equals(scenario)).findFirst().orElseThrow();
    }

    private static DoubleStream values(List<Bars> bars) {
        return bars.stream().flatMap(group -> group.values().stream()).mapToDouble(Double::doubleValue);
    }

    private static Axis logAxis(List<Bars> bars, boolean speedup) {
        double min = values(bars).min().orElseThrow();
        double max = values(bars).max().orElseThrow();
        if (speedup) {
            min = Math.min(min, 0.5);
            max = Math.max(max, 2);
        }
        var ticks = new TreeSet<Double>();
        int low = (int) Math.floor(Math.log10(min));
        int high = (int) Math.ceil(Math.log10(max));
        for (int power = low; power <= high; power++) ticks.add(Math.pow(10, power));
        if (speedup) ticks.add(1.0);
        return new Axis(List.copyOf(ticks), Math::log10, speedup ? 1 : ticks.getFirst(),
                speedup ? "speedup (×, log scale)" : "milliseconds (log scale)");
    }

    private static void plot(Path path, String title, String subtitle, List<Bars> bars,
                             List<String> series, List<String> colors, Axis axis) throws IOException {
        int top = 126, left = 161, width = 704, groupHeight = 16 * series.size() + 21;
        int bottom = top + groupHeight * bars.size();
        int height = bottom + 61;
        var svg = new StringBuilder();
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"980\" height=\"").append(height)
                .append("\" viewBox=\"0 0 980 ").append(height).append("\" role=\"img\">\n");
        svg.append("<title>").append(xml(title)).append("</title><desc>").append(xml(subtitle)).append("</desc>\n");
        svg.append("<rect width=\"100%\" height=\"100%\" fill=\"white\"/>\n");
        svg.append("<g font-family=\"Segoe UI, Arial, sans-serif\" fill=\"#162233\">\n");
        label(svg, 24, 34, 23, "start", title);
        label(svg, 24, 59, 14, "start", subtitle);
        int legendX = left;
        for (int i = 0; i < series.size(); i++) {
            rect(svg, legendX, 78, 12, 12, colors.get(i));
            label(svg, legendX + 18, 89, 12, "start", series.get(i));
            legendX += 105;
        }

        double lo = axis.transform().applyAsDouble(axis.ticks().getFirst());
        double hi = axis.transform().applyAsDouble(axis.ticks().getLast());
        DoubleUnaryOperator position = value -> left + width * (axis.transform().applyAsDouble(value) - lo) / (hi - lo);
        for (double tick : axis.ticks()) {
            double x = position.applyAsDouble(tick);
            svg.append("<path d=\"M").append(number(x)).append(' ').append(top).append("V").append(bottom)
                    .append("\" stroke=\"").append(tick == axis.reference() ? "#8190a1" : "#dfe5eb").append("\"/>\n");
            label(svg, x, bottom + 20, 12, "middle", valueLabel(tick));
        }
        label(svg, left + width / 2.0, bottom + 46, 13, "middle", axis.unit());

        double reference = position.applyAsDouble(axis.reference());
        for (int group = 0; group < bars.size(); group++) {
            var bar = bars.get(group);
            int y = top + group * groupHeight + 8;
            label(svg, left - 12, y + series.size() * 8 + 2, 13, "end", bar.label());
            for (int i = 0; i < bar.values().size(); i++) {
                double value = bar.values().get(i);
                double x = position.applyAsDouble(value);
                rect(svg, Math.min(reference, x), y + i * 16, Math.abs(x - reference), 10, colors.get(i));
                boolean leftward = x < reference;
                label(svg, x + (leftward ? -5 : 5), y + i * 16 + 9, 11,
                        leftward ? "end" : "start", valueLabel(value));
            }
        }
        svg.append("</g></svg>\n");
        Files.writeString(path, svg);
    }

    private static String valueLabel(double value) {
        return java.math.BigDecimal.valueOf(value).round(new java.math.MathContext(3)).stripTrailingZeros().toPlainString();
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static void rect(StringBuilder svg, double x, int y, double width, int height, String color) {
        svg.append("<rect x=\"").append(number(x)).append("\" y=\"").append(y)
                .append("\" width=\"").append(number(width)).append("\" height=\"").append(height)
                .append("\" fill=\"").append(color).append("\"/>\n");
    }

    private static void label(StringBuilder svg, double x, int y, int size, String anchor, String value) {
        svg.append("<text x=\"").append(number(x)).append("\" y=\"").append(y).append("\" font-size=\"")
                .append(size).append("\" text-anchor=\"").append(anchor).append("\">")
                .append(xml(value)).append("</text>\n");
    }

    private static String xml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
