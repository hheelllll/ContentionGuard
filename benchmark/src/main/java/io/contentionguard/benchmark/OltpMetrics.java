package io.contentionguard.benchmark;

import io.contentionguard.server.transaction.JdbcTransactions.AttemptData;
import io.contentionguard.server.transaction.JdbcTransactions.Stage;
import io.contentionguard.server.transaction.JdbcTransactions.PhysicalOutcome;
import io.contentionguard.verifier.HistoryVerifier;
import io.contentionguard.verifier.InvariantReport;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

final class OltpMetrics implements AutoCloseable {
    record Latency(int n, double mean, double p50, double p95, double p99, double max) {
        static Latency of(long[] nanos) {
            if (nanos.length == 0) return new Latency(0, 0, 0, 0, 0, 0);
            Arrays.sort(nanos);
            return new Latency(nanos.length, Arrays.stream(nanos).average().orElseThrow() / 1e6,
                    quantile(nanos, .50), quantile(nanos, .95), quantile(nanos, .99), nanos[nanos.length - 1] / 1e6);
        }

        private static double quantile(long[] sorted, double p) {
            return sorted[(int) Math.ceil(p * sorted.length) - 1] / 1e6;
        }
    }

    private static final String LATENCY = "n,mean_ms,p50_ms,p95_ms,p99_ms,max_ms";
    static final String SUMMARY = "run_id,order,source_commit,source_tree_sha256,dataset_fingerprint,workload_fingerprint,"
            + "strategy,workload,workers,theta,seed,repeat,requests,duration_seconds,request_tps,write_goodput,"
            + "apply_goodput,approve_goodput,reject_goodput,drop_goodput,read_tps,write_tps,"
            + "read_requests,write_requests,write_commits,business_rejects,tech_failures,queue_full,retry_exhausted,unexpected_errors,"
            + "write_attempts,committed_write_tx,aborted_write_tx,read_attempts,committed_read_tx,aborted_read_tx,"
            + "occ_conflicts,occ_course,occ_student,occ_recheck,ssi_failures,ssi_update,ssi_commit,ssi_other,deadlocks,"
            + "active_unique_conflicts,retries,retry_amplification,read_retry_amplification,all_retry_amplification,retry_rate,backoff_total_ms,"
            + "queue_mean_ms,queue_p95_ms,queue_max_depth,queue_max_waiting,db_mean_ms,connection_mean_ms,connection_p95_ms,lock_mean_ms,routing_mean_ms,java_cpu_seconds,"
            + "pg_database_commits_delta,pg_database_rollbacks_delta,pg_database_deadlocks_delta,all_p50_ms,all_p95_ms,"
            + "all_p99_ms,write_p99_ms,read_p99_ms,snapshot,conservation,effects,i5_history,i6_history,"
            + "batch_limit,adaptive_profile,batch_mean,batch_p50,batch_p95,batch_p99,batch_max,"
            + "confirmed_rollbacks,unknown_commits,unconfirmed_rollbacks,batch_failures,batch_failed_requests,"
            + "batch_amortization,course_locks,student_locks,connection_acquisitions,routing_connections,batch_execution_mean_ms";

    private final Csv summary, latency, invariants, outcomes, resources, distribution;
    private final Csv epochs, epochCourses, epochEvents;
    private final Path output;

    OltpMetrics(Path output, String mode) throws IOException {
        this.output = output;
        summary = new Csv(output, switch (mode) {
            case "Pilot" -> "pilot-summary.csv";
            case "BatchPilot" -> "batch-pilot.csv";
            case "AdaptivePilot" -> "adaptive-pilot.csv";
            default -> "benchmark-summary.csv";
        }, SUMMARY);
        latency = new Csv(output, "latency.csv", "run_id,category," + LATENCY);
        invariants = new Csv(output, "invariant-results.csv",
                "run_id,check,snapshot_violations,sample_keys,conservation,effects,i5_history,i6_history,global_conservation,"
                        + "initial_confirmed,final_confirmed,initial_pending,final_pending,applied,approved,rejected,dropped,issues");
        outcomes = new Csv(output, "outcomes.csv", "run_id,operation,outcome,reason,count");
        resources = new Csv(output, "course-results.csv", "run_id,course,completed,write_commits," + LATENCY + ",queue_mean_ms,queue_p95_ms");
        distribution = new Csv(output, "batch-distribution.csv", "run_id,level,batch_size,physical_transactions");
        boolean dynamic = mode.equals("DynamicHotspot");
        epochs = dynamic ? new Csv(output, "dynamic-hotspot.csv", "run_id,strategy,repeat,epoch,hot_course,requests,committed,"
                + "physical_attempts,duration_seconds,goodput,p95_ms,p99_ms,mean_batch,max_batch,boundary_wall_ms,worker_barrier_wait_ms") : null;
        epochCourses = dynamic ? new Csv(output, "dynamic-courses.csv",
                "run_id,strategy,repeat,epoch,course,requests,physical_attempts,mean_batch,max_batch,p99_ms,"
                        + "cold,low,medium,hot,level_changes,first_level,last_level,first_hot_dispatch,first_hot_ms") : null;
        epochEvents = dynamic ? new Csv(output, "dynamic-level-events.csv",
                "run_id,strategy,repeat,epoch,batch_id,course,batch_size,previous_level,level,queue_depth,depth_ewma,elapsed_ms") : null;
    }

    void run(String id, int order, String commit, String diff, String dataset, String fingerprint,
             OltpBenchmark.Condition condition, long seed, int repeat, OltpBenchmark.Measurement measurement,
             InvariantReport snapshot, HistoryVerifier.Report history, boolean global,
             OltpDatabase.Stats stats) throws IOException {
        var results = measurement.results();
        double seconds = measurement.nanos() / 1e9;
        var writes = results.stream().filter(r -> !r.request().kind().read()).toList();
        var reads = results.stream().filter(r -> r.request().kind().read()).toList();
        var successes = writes.stream().filter(OltpOperations.Result::committed).toList();
        var rejected = results.stream().filter(r -> r.outcome().equals("BUSINESS_REJECTED")).toList();
        var technical = results.stream().filter(r -> !r.committed() && !r.outcome().equals("BUSINESS_REJECTED")).toList();
        var writeAttempts = physical(writes);
        var readAttempts = physical(reads);
        long commitWrites = writeAttempts.stream().filter(a -> physicalOutcome(a) == PhysicalOutcome.COMMITTED).count();
        long rolledBack = writeAttempts.stream().filter(a -> physicalOutcome(a) == PhysicalOutcome.ROLLED_BACK).count();
        long unknown = writeAttempts.stream().filter(a -> physicalOutcome(a) == PhysicalOutcome.UNKNOWN_COMMIT_OUTCOME).count();
        long unconfirmed = writeAttempts.stream().filter(a -> physicalOutcome(a) == PhysicalOutcome.ROLLBACK_UNCONFIRMED).count();
        var groups = writes.stream().map(OltpOperations.Result::lastAttempt).filter(a -> a != null && a.batch() != null)
                .map(a -> a.batch().batch()).distinct().toList();
        long failedGroups = groups.stream().filter(group -> group.failed()).count();
        long affected = groups.stream().filter(group -> group.failed()).mapToLong(group -> group.size()).sum();
        int[] sizes = writeAttempts.stream().mapToInt(OltpMetrics::batchSize).sorted().toArray();
        var countsByBatch = writeAttempts.stream().collect(Collectors.groupingBy(a -> {
            String level = a.batch() == null ? "SINGLE" : a.batch().batch().policy().level();
            return List.of(level, Integer.toString(batchSize(a)));
        }, Collectors.counting()));
        for (var group : countsByBatch.entrySet().stream().sorted(Comparator.comparing(e -> e.getKey().toString())).toList()) {
            distribution.row(id, group.getKey().getFirst(), group.getKey().getLast(), group.getValue());
        }
        long commitReads = readAttempts.stream().filter(AttemptData::committed).count();
        var all = latency(id, "all", results, OltpMetrics::elapsed);
        var writeLatency = latency(id, "successful_write", successes, OltpMetrics::elapsed);
        var readLatency = latency(id, "read", reads, OltpMetrics::elapsed);
        latency(id, "business_rejection", rejected, OltpMetrics::elapsed);
        latency(id, "technical_failure", technical, OltpMetrics::elapsed);
        var hot = writes.stream().collect(Collectors.groupingBy(r -> r.request().course(), Collectors.counting()))
                .entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey())).limit(1).map(Map.Entry::getKey).findFirst().orElse("");
        latency(id, "hottest_write_course", writes.stream().filter(r -> r.request().course().equals(hot)).toList(), OltpMetrics::elapsed);
        latency(id, "other_write_courses", writes.stream().filter(r -> !r.request().course().equals(hot)).toList(), OltpMetrics::elapsed);

        var queue = latency(id, "b4_admitted_queue_wait",
                writes.stream().filter(r -> r.observation().queueNanos() > 0).toList(), r -> r.observation().queueNanos());
        var retryAttempts = writes.stream().flatMap(r -> r.observation().attempts().stream()).toList();
        long retry = retryAttempts.stream().filter(a -> a.number() > 1).count();
        long ssi = failures(writeAttempts, "40001", null);
        long update = failures(writeAttempts, "40001", Stage.UPDATE);
        long commitFailures = failures(writeAttempts, "40001", Stage.COMMIT);
        var readAttemptsCount = readAttempts.size();
        var written = successes.stream().collect(Collectors.groupingBy(r -> r.request().kind(), Collectors.counting()));
        long retried = writes.stream().filter(r -> r.observation().attempts().size() > 1).count();
        summary.row(id, order, commit, diff, dataset, fingerprint, condition.strategy(), condition.workload(),
                condition.workers(), condition.theta(), seed, repeat, results.size(), seconds, results.size() / seconds,
                successes.size() / seconds, rate(written, OltpOperations.Kind.APPLY, seconds),
                rate(written, OltpOperations.Kind.APPROVE, seconds), rate(written, OltpOperations.Kind.REJECT, seconds),
                rate(written, OltpOperations.Kind.DROP, seconds), reads.size() / seconds, writes.size() / seconds,
                reads.size(), writes.size(), successes.size(), rejected.size(), technical.size(), total(technical, "QUEUE_FULL"),
                total(technical, "RETRY_EXHAUSTED"), total(technical, "ERROR"), writeAttempts.size(), commitWrites,
                rolledBack, readAttemptsCount, commitReads, readAttemptsCount - commitReads,
                conflicts(writeAttempts, null), conflicts(writeAttempts, Stage.CAS_COURSE),
                conflicts(writeAttempts, Stage.CAS_STUDENT), conflicts(writeAttempts, Stage.RECHECK), ssi, update, commitFailures,
                ssi - update - commitFailures, failures(writeAttempts, "40P01", null), failures(writeAttempts, "23505", null),
                retry, writes.isEmpty() ? 0 : (double) writeAttempts.size() / writes.size(),
                reads.isEmpty() ? 0 : (double) readAttempts.size() / reads.size(),
                (double) (readAttempts.size() + writeAttempts.size()) / results.size(),
                writes.isEmpty() ? 0 : (double) retried / writes.size(),
                retryAttempts.stream().mapToLong(AttemptData::backoffNanos).sum() / 1e6,
                queue.mean(), queue.p95(), writes.stream().mapToInt(r -> r.observation().queueDepth()).max().orElse(0),
                measurement.maximumWaiting(), mean(writeAttempts, AttemptData::databaseNanos),
                mean(writeAttempts, AttemptData::connectionNanos),
                Latency.of(writeAttempts.stream().mapToLong(AttemptData::connectionNanos).toArray()).p95(),
                mean(writeAttempts, AttemptData::lockNanos),
                writes.stream().mapToLong(r -> r.observation().routingNanos()).average().orElse(0) / 1e6,
                measurement.javaCpuNanos() / 1e9, stats.commits(), stats.rollbacks(), stats.deadlocks(), all.p50(), all.p95(), all.p99(), writeLatency.p99(),
                readLatency.p99(), snapshot.isPassed() ? "PASS" : "FAIL", history.conservation(), history.effects(),
                history.i5History(), history.i6History(), condition.batchLimit(), condition.profile(),
                Arrays.stream(sizes).average().orElse(0), sizeRank(sizes, .50), sizeRank(sizes, .95),
                sizeRank(sizes, .99), sizes.length == 0 ? 0 : sizes[sizes.length - 1], rolledBack, unknown, unconfirmed,
                failedGroups, affected, commitWrites == 0 ? 0 : (double) successes.size() / commitWrites,
                writeAttempts.stream().mapToLong(AttemptData::courseLocks).sum(),
                writeAttempts.stream().mapToLong(AttemptData::studentLocks).sum(),
                writeAttempts.stream().mapToLong(AttemptData::connectionAcquisitions).sum(),
                writes.stream().filter(r -> r.observation().routingConnectionNanos() > 0).count(),
                groups.stream().mapToLong(g -> g.executionNanos()).average().orElse(0) / 1e6);

        for (var check : snapshot.checks()) {
            var counts = history.counts();
            invariants.row(id, check.invariant(), check.violations(), String.join("|", check.sampleKeys()),
                    history.conservation(), history.effects(), history.i5History(), history.i6History(),
                    global ? "PASS" : "FAIL", counts.initialConfirmed(), counts.finalConfirmed(), counts.initialPending(),
                    counts.finalPending(), counts.committedApplies(), counts.committedApprovals(),
                    counts.committedRejections(), counts.committedDrops(), String.join("|", history.issues()));
        }
        var byOutcome = results.stream().collect(Collectors.groupingBy(r ->
                List.of(r.request().kind().name(), r.outcome(), r.reason() == null ? "" : r.reason()),
                Collectors.counting()));
        for (var entry : byOutcome.entrySet().stream().sorted(Comparator.comparing(e -> e.getKey().toString())).toList()) {
            outcomes.row(id, entry.getKey().get(0), entry.getKey().get(1), entry.getKey().get(2), entry.getValue());
        }

        var byCourse = results.stream().filter(r -> r.request().kind() != OltpOperations.Kind.READ_APPLICATIONS)
                .collect(Collectors.groupingBy(r -> r.request().course(), TreeMap::new, Collectors.toList()));
        for (var entry : byCourse.entrySet()) {
            var group = entry.getValue();
            var detail = Latency.of(group.stream().mapToLong(OltpMetrics::elapsed).toArray());
            var courseQueue = Latency.of(group.stream().mapToLong(r -> r.observation().queueNanos()).toArray());
            resources.row(id, entry.getKey(), group.size(), group.stream()
                    .filter(r -> !r.request().kind().read() && r.committed()).count(),
                    detail.n(), detail.mean(), detail.p50(), detail.p95(), detail.p99(), detail.max(), courseQueue.mean(), courseQueue.p95());
        }

        try (var requests = new Csv(output, id + "-requests.csv.gz",
                     "run_id,request_id,worker,operation,student_id,course_id,requested_application_id,actual_application_id,"
                             + "outcome,terminal_reason,final_sqlstate,attempts,retries,duration_nanos,queue_wait_nanos,"
                             + "course_jobs_ahead,route_nanos,route_pool_nanos,batch_id,batch_position,batch_size");
             var attempts = new Csv(output, id + "-attempts.csv.gz",
                     "run_id,request_id,attempt_id,attempt,stage,physical,committed,reason,sqlstate,connection_nanos,"
                             + "database_nanos,observed_lock_nanos,backoff_nanos,course,student,period,validation_time,"
                             + "window_start,window_end,window_active,before_id,before_status,before_created,before_decided,"
                             + "before_admin,after_id,after_status,after_created,after_decided,after_admin,"
                             + "physical_transaction_id,batch_id,batch_position,batch_size,adaptive_level,previous_level,group_queue_depth,"
                             + "group_oldest_wait_ns,depth_ewma,physical_outcome,batch_failed,batch_failure_stage,batch_execution_ns,"
                             + "course_locks,student_locks,connection_acquisitions")) {
            for (int i = 0; i < results.size(); i++) {
                var r = results.get(i);
                var q = r.request();
                var obs = r.observation();
                var member = r.lastAttempt() == null ? null : r.lastAttempt().batch();
                requests.row(id, q.id(), i % condition.workers(), q.kind(), q.student(), q.course(), q.application(),
                        r.applicationId(), r.outcome(), r.reason(), r.lastAttempt() == null ? null : r.lastAttempt().sqlState(),
                        obs.attempts().size(), Math.max(0, obs.attempts().size() - 1), obs.durationNanos(), obs.queueNanos(),
                        obs.queueDepth(), obs.routingNanos(), obs.routingConnectionNanos(),
                        member == null ? null : member.batch().id(), member == null ? null : member.position(),
                        member == null ? null : member.batch().size());
                for (var attempt : obs.attempts()) trace(attempts, id, q.id(), attempt);
            }
        }
        for (var file : List.of(summary, latency, invariants, outcomes, resources, distribution)) file.flush();
        if (epochs != null) writeEpochs(id, condition, repeat, measurement);
    }

    private void writeEpochs(String run, OltpBenchmark.Condition condition, int repeat,
                             OltpBenchmark.Measurement measurement) throws IOException {
        for (var epoch : measurement.epochs()) {
            var rows = measurement.results().subList(epoch.from(), epoch.to());
            var time = Latency.of(rows.stream().mapToLong(OltpMetrics::elapsed).toArray());
            double seconds = epoch.nanos() / 1e9;
            long committed = rows.stream().filter(OltpOperations.Result::committed).count();
            var attempts = physical(rows);
            String hot = epoch.number() == 1 ? "" : OltpWorkload.W5_HOT_COURSES.get(epoch.number() - 2);
            epochs.row(run, condition.strategy(), repeat, epoch.number(), hot, rows.size(), committed, attempts.size(),
                    seconds, committed / seconds, time.p95(), time.p99(), attempts.stream().mapToInt(OltpMetrics::batchSize).average().orElse(0),
                    attempts.stream().mapToInt(OltpMetrics::batchSize).max().orElse(0), epoch.boundaryNanos() / 1e6,
                    epoch.workerWaitNanos() / 1e6);
            var byCourse = rows.stream().collect(Collectors.groupingBy(r -> r.request().course(), TreeMap::new, Collectors.toList()));
            for (var entry : byCourse.entrySet()) {
                var cohort = entry.getValue();
                var physical = physical(cohort);
                var groups = physical.stream().filter(a -> a.batch() != null).map(a -> a.batch().batch())
                        .sorted(Comparator.comparingLong(group -> group.id())).toList();
                int firstHot = 0;
                double firstHotMs = 0;
                int changes = 0;
                for (int position = 0; position < groups.size(); position++) {
                    var group = groups.get(position);
                    double millis = (group.pickedNanos() - epoch.startedNanos()) / 1e6;
                    if (firstHot == 0 && group.policy().level().equals("HOT")) {
                        firstHot = position + 1;
                        firstHotMs = millis;
                    }
                    if (!group.policy().level().equals(group.policy().previous())) {
                        changes++;
                        epochEvents.row(run, condition.strategy(), repeat, epoch.number(), group.id(), entry.getKey(),
                                group.size(), group.policy().previous(), group.policy().level(), group.depth(),
                                group.policy().depthEwma(), millis);
                    }
                }
                var levels = groups.stream().collect(Collectors.groupingBy(g -> g.policy().level(), Collectors.counting()));
                epochCourses.row(run, condition.strategy(), repeat, epoch.number(), entry.getKey(), cohort.size(),
                        physical.size(), physical.stream().mapToInt(OltpMetrics::batchSize).average().orElse(0),
                        physical.stream().mapToInt(OltpMetrics::batchSize).max().orElse(0),
                        Latency.of(cohort.stream().mapToLong(OltpMetrics::elapsed).toArray()).p99(),
                        levels.getOrDefault("COLD", 0L), levels.getOrDefault("LOW", 0L), levels.getOrDefault("MEDIUM", 0L),
                        levels.getOrDefault("HOT", 0L), changes,
                        groups.isEmpty() ? "" : groups.getFirst().policy().level(),
                        groups.isEmpty() ? "" : groups.getLast().policy().level(), firstHot == 0 ? null : firstHot,
                        firstHot == 0 ? null : firstHotMs);
            }
        }
        epochs.flush();
        epochCourses.flush();
        epochEvents.flush();
    }

    private static void trace(Csv csv, String run, String request, AttemptData a) throws IOException {
        var values = new ArrayList<Object>(Arrays.asList(run, request, run + ":" + request + ":" + a.number(), a.number(),
                a.stage(), a.physical(), a.committed(), a.reason(), a.sqlState(), a.connectionNanos(),
                a.databaseNanos(), a.lockNanos(), a.backoffNanos()));
        var resources = a.resources();
        var window = a.window();
        values.addAll(resources == null ? Arrays.asList(null, null) : List.of(resources.course(), resources.student()));
        values.addAll(window == null ? Arrays.asList(null, null, null, null, null)
                : List.of(window.periodId(), window.checked(), window.start(), window.end(), window.active()));
        for (var row : Arrays.asList(a.before(), a.after())) {
            values.addAll(row == null ? Arrays.asList(null, null, null, null, null)
                    : Arrays.asList(row.id(), row.status(), row.createdAt(), row.decidedAt(), row.decidedBy()));
        }
        var member = a.batch();
        if (member == null) {
            values.addAll(Arrays.asList(a.physical() ? run + ":" + request + ":" + a.number() : null,
                    null, null, null, null, null, null, null, null, physicalOutcome(a), false, null, null));
        } else {
            var group = member.batch();
            values.addAll(Arrays.asList(group.outcome() == PhysicalOutcome.NOT_STARTED ? null : run + ":batch:" + group.id(),
                    group.id(), member.position(), group.size(), group.policy().level(), group.policy().previous(),
                    group.depth(), group.oldestWaitNanos(), group.policy().depthEwma(), group.outcome(), group.failed(),
                    group.failureStage(), a.physical() ? group.executionNanos() : null));
        }
        values.addAll(List.of(a.courseLocks(), a.studentLocks(), a.connectionAcquisitions()));
        csv.row(values.toArray());
    }

    private static PhysicalOutcome physicalOutcome(AttemptData attempt) {
        if (attempt.batch() != null) return attempt.batch().batch().outcome();
        if (!attempt.physical()) return PhysicalOutcome.NOT_STARTED;
        return attempt.committed() ? PhysicalOutcome.COMMITTED : PhysicalOutcome.ROLLED_BACK;
    }

    private static int batchSize(AttemptData attempt) {
        return attempt.batch() == null ? 1 : attempt.batch().batch().size();
    }

    private static int sizeRank(int[] sizes, double p) {
        return sizes.length == 0 ? 0 : sizes[(int) Math.ceil(p * sizes.length) - 1];
    }

    private Latency latency(String id, String name, List<OltpOperations.Result> results,
                            ToLongFunction<OltpOperations.Result> time) throws IOException {
        var value = Latency.of(results.stream().mapToLong(time).toArray());
        latency.row(id, name, value.n(), value.mean(), value.p50(), value.p95(), value.p99(), value.max());
        return value;
    }

    private static long elapsed(OltpOperations.Result result) { return result.observation().durationNanos(); }

    private static List<AttemptData> physical(List<OltpOperations.Result> results) {
        return results.stream().flatMap(r -> r.observation().attempts().stream()).filter(AttemptData::physical).toList();
    }

    private static long total(List<OltpOperations.Result> results, String outcome) {
        return results.stream().filter(r -> r.outcome().equals(outcome)).count();
    }

    private static long failures(List<AttemptData> attempts, String sqlState, Stage stage) {
        return attempts.stream().filter(a -> sqlState.equals(a.sqlState()) && (stage == null || stage == a.stage())).count();
    }

    private static long conflicts(List<AttemptData> attempts, Stage stage) {
        return attempts.stream().filter(a -> "OCC_VERSION_CONFLICT".equals(a.reason())
                && (stage == null || stage == a.stage())).count();
    }

    private static double rate(Map<OltpOperations.Kind, Long> counts, OltpOperations.Kind kind, double seconds) {
        return counts.getOrDefault(kind, 0L) / seconds;
    }

    private static double mean(List<AttemptData> attempts, ToLongFunction<AttemptData> duration) {
        return attempts.stream().mapToLong(duration).average().orElse(0) / 1e6;
    }

    @Override
    public void close() throws IOException {
        try (summary; latency; invariants; outcomes; resources; distribution; epochs; epochCourses; epochEvents) {
        }
    }
}
