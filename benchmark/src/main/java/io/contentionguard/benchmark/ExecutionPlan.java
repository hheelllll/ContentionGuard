package io.contentionguard.benchmark;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

record ExecutionPlan(String json, JsonNode document) {
    static ExecutionPlan measure(Connection db, QueryWorkload.Scenario scenario)
            throws SQLException, IOException {
        try (var statement = db.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)\n" + scenario.sql())) {
            scenario.bind(statement);
            try (var result = statement.executeQuery()) {
                result.next();
                return parse(result.getString(1));
            }
        }
    }

    static ExecutionPlan parse(String json) throws IOException {
        return new ExecutionPlan(json, QueryWorkload.JSON.readTree(json).get(0));
    }

    JsonNode root() { return document.required("Plan"); }
    double planningMs() { return document.required("Planning Time").asDouble(); }
    double executionMs() { return document.required("Execution Time").asDouble(); }
    long hits() { return root().path("Shared Hit Blocks").asLong(); }
    long reads() { return root().path("Shared Read Blocks").asLong(); }

    void save(Path destination) throws IOException {
        Files.writeString(destination, json + "\n");
    }

    void writeNodes(Csv csv, String file) throws IOException {
        nodes(csv, file, "0", root());
    }

    private static void nodes(Csv csv, String file, String path, JsonNode node) throws IOException {
        csv.row(file, path, field(node, "Node Type"), field(node, "Relation Name"), field(node, "Index Name"),
                field(node, "Join Type"), field(node, "Strategy"), field(node, "Sort Method"),
                field(node, "Plan Rows"), field(node, "Actual Rows"), field(node, "Actual Loops"),
                field(node, "Shared Hit Blocks"), field(node, "Shared Read Blocks"),
                field(node, "Rows Removed by Filter"), field(node, "Rows Removed by Index Recheck"));
        var children = node.path("Plans");
        for (int i = 0; i < children.size(); i++) nodes(csv, file, path + "/" + i, children.get(i));
    }

    String readable() {
        var output = new StringBuilder();
        describe(output, root(), 0);
        output.append("Planning Time: ").append(planningMs()).append(" ms\n");
        output.append("Execution Time: ").append(executionMs()).append(" ms\n");
        return output.toString();
    }

    private static void describe(StringBuilder output, JsonNode node, int level) {
        String indent = "  ".repeat(level);
        output.append(indent).append(field(node, "Node Type"));
        if (node.has("Relation Name")) output.append(" on ").append(field(node, "Relation Name"));
        if (node.has("Index Name")) output.append(" using ").append(field(node, "Index Name"));
        output.append("  (estimated rows=").append(field(node, "Plan Rows"))
                .append(", actual rows=").append(field(node, "Actual Rows"))
                .append(", loops=").append(field(node, "Actual Loops"))
                .append(", shared hit=").append(node.path("Shared Hit Blocks").asLong())
                .append(", shared read=").append(node.path("Shared Read Blocks").asLong()).append(")\n");
        for (String key : new String[]{"Join Type", "Strategy", "Sort Method", "Sort Key", "Index Cond", "Filter",
                "Recheck Cond", "Hash Cond", "Rows Removed by Filter", "Heap Fetches"}) {
            if (node.has(key)) output.append(indent).append("  ").append(key).append(": ")
                    .append(node.get(key).isArray() ? node.get(key) : field(node, key)).append('\n');
        }
        for (var child : node.path("Plans")) describe(output, child, level + 1);
    }

    private static String field(JsonNode node, String name) {
        return node.path(name).asText("");
    }
}
