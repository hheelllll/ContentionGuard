package io.contentionguard.verifier;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.contentionguard.verifier.AdversarialSuite.Run;
import io.contentionguard.verifier.HistoryVerifier.Operation;
import io.contentionguard.verifier.HistoryVerifier.Outcome;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;

import static io.contentionguard.verifier.HistoryVerifier.Outcome.*;

final class Results {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INVARIANTS = "i1,i2,i3,i4,i5,i6";
    private static final String HISTORY = "conservation,effects,i5_history,i6_history,initial_confirmed,final_confirmed,"
            + "initial_pending,final_pending,committed_applies,committed_approvals,committed_rejections,committed_drops,history_issues";
    private static final String OPERATION = "op_id,action,application_id,student_id,course_id,outcome,error_or_sqlstate,"
            + "duration_nanos,stage,window_period_id,window_checked_at,window_start_at,window_end_at,window_active,"
            + "before_status,after_status,created_at,decided_at,decided_by";

    private Results() {}

    static void writeAdversarial(Path out, List<Run> runs) throws IOException {
        String runId = out.getFileName().toString();
        var groups = new LinkedHashMap<String, List<Run>>();
        try (var summary = new Csv(out, "adversarial-runs.csv",
                "run_id,scenario,protocol,repeat,schema,committed,business_rejected,rejection_code,40001_update,40001_commit,"
                        + "40P01,errors,observed_value," + INVARIANTS + ",snapshot," + HISTORY + ",violation_samples,matched");
             var operations = new Csv(out, "adversarial-operations.csv",
                     "run_id,scenario,protocol,repeat,schema," + OPERATION)) {
            for (var run : runs) {
                var ops = run.operations();
                summary.row(Arrays.asList(runId, run.scenario(), run.protocol().label, run.repeat(), run.schema(),
                                count(ops, COMMITTED), count(ops, BUSINESS_REJECTED), rejection(ops),
                                serialization(ops, "UPDATE"), serialization(ops, "COMMIT"), count(ops, DEADLOCK), count(ops, ERROR),
                                run.observedValue()),
                        counts(run.snapshot()), List.of(verdict(run.snapshot())), history(run.history()),
                        List.of(samples(run.snapshot()), run.matched()));
                for (var op : ops) {
                    operations.row(List.of(runId, run.scenario(), run.protocol().label, run.repeat(), run.schema()), operation(op));
                }
                groups.computeIfAbsent(run.scenario() + "/" + run.protocol().label, ignored -> new ArrayList<>()).add(run);
            }
        }
        try (var summary = new Csv(out, "adversarial-summary.csv",
                "run_id,scenario,protocol,runs,matched,committed,business_rejected,rejection_code,"
                        + "40001_update,40001_commit,40P01,errors," + INVARIANTS + ",snapshot_passes,conservation_passes,"
                        + "effects_passes,i5_history_passes,i6_history_passes")) {
            System.out.printf("%-5s %-13s %7s %7s %7s %7s %7s %7s  %s%n", "Case", "Protocol", "Matched",
                    "Commit", "Reject", "40001-U", "40001-C", "40P01", "I1-I6 counts");
            for (var group : groups.values()) {
                var first = group.getFirst();
                var ops = group.stream().flatMap(run -> run.operations().stream()).toList();
                long matched = group.stream().filter(Run::matched).count();
                var violations = new ArrayList<Long>();
                for (int i = 0; i < first.snapshot().checks().size(); i++) {
                    int invariant = i;
                    violations.add(group.stream().mapToLong(run -> run.snapshot().checks().get(invariant).violations()).sum());
                }
                long commits = count(ops, COMMITTED), rejections = count(ops, BUSINESS_REJECTED);
                long update = serialization(ops, "UPDATE"), commit = serialization(ops, "COMMIT"), deadlock = count(ops, DEADLOCK);
                summary.row(List.of(runId, first.scenario(), first.protocol().label, group.size(), matched, commits,
                                rejections, rejection(ops), update, commit, deadlock, count(ops, ERROR)), violations,
                        List.of(group.stream().filter(run -> run.snapshot().isPassed()).count(),
                                group.stream().filter(run -> run.history().conservation() == HistoryVerifier.Verdict.PASS).count(),
                                group.stream().filter(run -> run.history().effects() == HistoryVerifier.Verdict.PASS).count(),
                                group.stream().filter(run -> run.history().i5History() == HistoryVerifier.Verdict.PASS).count(),
                                group.stream().filter(run -> run.history().i6History() == HistoryVerifier.Verdict.PASS).count()));
                System.out.printf("%-5s %-13s %7s %7d %7d %7d %7d %7d  %s%n", first.scenario(), first.protocol().label,
                        matched + "/" + group.size(), commits, rejections, update, commit, deadlock, violations);
            }
        }
    }

    static void writeHttp(Path out, HttpAdversary.Run run) throws IOException {
        String runId = out.getFileName().toString();
        var ops = run.exchanges().stream().map(HttpAdversary.Exchange::operation).toList();
        try (var log = new Csv(out, "http-b1-operations.csv",
                "run_id,schema,server_pid,port,cohort,method,path,http_status,response_body," + OPERATION);
             var summary = new Csv(out, "http-b1-verification.csv",
                     "run_id,schema,server_pid,port,cohort,requests,committed,business_rejected,rejection_code,observed_value,"
                             + "http_500,server_40P01,pg_database_deadlock_delta," + INVARIANTS + ",snapshot,"
                             + HISTORY + ",violation_samples,matched")) {
            var source = List.of(runId, run.schema(), run.serverPid(), run.port());
            for (var exchange : run.exchanges()) {
                log.row(source, List.of(exchange.group(), "POST", exchange.path(), exchange.status(), exchange.body()),
                        operation(exchange.operation()));
            }
            List<String> runOnlyFields = java.util.Collections.nCopies(24, "");
            for (var group : run.groups()) {
                summary.row(source, List.of(group.group(), group.sent(), group.committed(), group.rejected(),
                        group.group().rejection, group.observedValue()), runOnlyFields, List.of(group.matched()));
                System.out.printf("A5 %-10s %d requests, %d committed, %d %s, database=%d%n",
                        group.group(), group.sent(), group.committed(), group.rejected(), group.group().rejection, group.observedValue());
            }
            summary.row(source, List.of("TOTAL", ops.size(), count(ops, COMMITTED), count(ops, BUSINESS_REJECTED),
                            rejection(ops), "", run.http500(), run.explicitDeadlocks(), run.databaseDeadlockDelta()),
                    counts(run.snapshot()), List.of(verdict(run.snapshot())), history(run.history()),
                    List.of(samples(run.snapshot()), run.matched()));
            System.out.printf("A5 Server JVM %d, snapshot=%s, conservation=%s, effects=%s, I5 history=%s, "
                            + "I6 history=%s, HTTP 500=%d, SQLSTATE 40P01=%d, pg_stat_database delta=%d%n",
                    run.serverPid(), verdict(run.snapshot()), run.history().conservation(), run.history().effects(),
                    run.history().i5History(), run.history().i6History(), run.http500(), run.explicitDeadlocks(),
                    run.databaseDeadlockDelta());
        }
    }

    private static long count(List<Operation> ops, Outcome outcome) {
        return ops.stream().filter(op -> op.outcome() == outcome).count();
    }

    private static long serialization(List<Operation> ops, String stage) {
        return ops.stream().filter(op -> op.outcome() == SERIALIZATION_FAILURE && stage.equals(op.stage())).count();
    }

    private static String rejection(List<Operation> ops) {
        return String.join("|", ops.stream().filter(op -> op.outcome() == BUSINESS_REJECTED)
                .map(Operation::errorOrSqlState).distinct().toList());
    }

    private static List<Long> counts(InvariantReport report) {
        return report.checks().stream().map(InvariantReport.Check::violations).toList();
    }

    private static String verdict(InvariantReport report) {
        return report.isPassed() ? "PASS" : "FAIL";
    }

    private static String samples(InvariantReport report) throws IOException {
        var data = new LinkedHashMap<String, List<String>>();
        for (var check : report.checks()) if (!check.isPassed()) data.put(check.invariant(), check.sampleKeys());
        return JSON.writeValueAsString(data);
    }

    private static List<?> history(HistoryVerifier.Report report) throws IOException {
        var c = report.counts();
        return List.of(report.conservation(), report.effects(), report.i5History(), report.i6History(),
                c.initialConfirmed(), c.finalConfirmed(), c.initialPending(), c.finalPending(), c.committedApplies(),
                c.committedApprovals(), c.committedRejections(), c.committedDrops(), JSON.writeValueAsString(report.issues()));
    }

    private static List<?> operation(Operation op) {
        var window = op.window();
        var before = op.before();
        var after = op.after();
        return Arrays.asList(op.opId(), op.action(), op.applicationId(), op.studentId(), op.courseId(), op.outcome(),
                op.errorOrSqlState(), op.durationNanos(), op.stage(), window == null ? null : window.periodId(),
                window == null ? null : window.checkedAt(), window == null ? null : window.startAt(),
                window == null ? null : window.endAt(), window == null ? null : window.active(),
                before == null ? null : before.status(), after == null ? null : after.status(),
                after != null ? after.createdAt() : before == null ? null : before.createdAt(),
                after == null ? null : after.decidedAt(), after == null ? null : after.decidedBy());
    }

    private static final class Csv implements AutoCloseable {
        private final BufferedWriter writer;
        private final int columns;

        Csv(Path dir, String name, String header) throws IOException {
            writer = Files.newBufferedWriter(dir.resolve(name));
            columns = header.split(",").length;
            writer.write(header);
            writer.newLine();
        }

        void row(List<?>... parts) throws IOException {
            var line = new StringJoiner(",");
            int fields = 0;
            for (var part : parts) {
                for (var value : part) {
                    fields++;
                    String field = Objects.toString(value, "");
                    if (field.contains(",") || field.contains("\"") || field.contains("\r") || field.contains("\n")) {
                        field = '"' + field.replace("\"", "\"\"") + '"';
                    }
                    line.add(field);
                }
            }
            if (fields != columns) throw new IllegalArgumentException("CSV expected " + columns + " columns, got " + fields);
            writer.write(line.toString());
            writer.newLine();
        }

        @Override
        public void close() throws IOException {
            writer.close();
        }
    }
}
