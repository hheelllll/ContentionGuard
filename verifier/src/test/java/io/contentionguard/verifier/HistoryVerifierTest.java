package io.contentionguard.verifier;

import io.contentionguard.common.ApiDtos.Status;
import io.contentionguard.verifier.HistoryVerifier.ApplicationRow;
import io.contentionguard.verifier.HistoryVerifier.Operation;
import io.contentionguard.verifier.HistoryVerifier.WindowEvidence;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.contentionguard.verifier.HistoryVerifier.Action.*;
import static io.contentionguard.verifier.HistoryVerifier.Outcome.*;
import static io.contentionguard.verifier.HistoryVerifier.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class HistoryVerifierTest {
    private static final Instant CREATED = Instant.parse("2026-11-25T00:00:00Z");
    private static final Instant DECIDED = CREATED.plusSeconds(10);
    private static final WindowEvidence OPEN = new WindowEvidence(1, DECIDED, CREATED, CREATED.plusSeconds(60), true);

    @Test
    void replaysApplyApproveRejectAndDropWithBothBalances() {
        var existing = row(1, Status.Pending, null);
        var rejected = row(1, Status.Rejected, DECIDED);
        var pending = row(2, Status.Pending, null);
        var confirmed = row(2, Status.Confirmed, DECIDED);
        var dropped = row(2, Status.Dropped, DECIDED);
        var report = HistoryVerifier.verify(Map.of(1L, existing), Map.of(1L, rejected, 2L, dropped), List.of(
                commit("drop", DROP, confirmed, dropped), commit("approve", APPROVE, pending, confirmed),
                commit("reject", REJECT, existing, rejected), commit("apply", APPLY, null, pending)));
        assertTrue(report.isPassed(), report.issues().toString());
        assertEquals(PASS, report.i5History());
        assertEquals(PASS, report.i6History());
        assertEquals(new HistoryVerifier.Counts(0, 0, 1, 0, 1, 1, 1, 1), report.counts());
    }

    @Test
    void rejectedRequestDoesNotClaimAnotherRequestsCommit() {
        var pending = row(1, Status.Pending, null);
        var confirmed = row(1, Status.Confirmed, DECIDED);
        var rejected = new Operation("loser", APPROVE, 1L, 2, "C1", BUSINESS_REJECTED, "INVALID_STATE",
                1, "HTTP", null, null, null);
        var report = HistoryVerifier.verify(Map.of(1L, pending), Map.of(1L, confirmed),
                List.of(rejected, commit("winner", APPROVE, pending, confirmed)));
        assertTrue(report.isPassed(), report.issues().toString());
        assertEquals(PASS, report.effects());
        assertEquals(NOT_VERIFIABLE, report.i5History());
        assertEquals(PASS, report.i6History());
    }

    @Test
    void catchesWrongApplicationEvenWhenAggregateCountsAgree() {
        var first = row(1, Status.Pending, null);
        var second = row(2, Status.Pending, null);
        var report = HistoryVerifier.verify(Map.of(1L, first, 2L, second),
                Map.of(1L, first, 2L, row(2, Status.Confirmed, DECIDED)),
                List.of(commit("wrong", APPROVE, first, row(1, Status.Confirmed, DECIDED))));
        assertEquals(PASS, report.conservation());
        assertEquals(FAIL, report.effects());
    }

    @Test
    void detectsUnexplainedAuditChangeAndNewFailedApplyRow() {
        var original = row(1, Status.Confirmed, DECIDED);
        var failed = new Operation("failed", APPLY, null, 2, "C2", ERROR, "TIMEOUT", 10, "HTTP", null, null, null);
        var report = HistoryVerifier.verify(Map.of(1L, original),
                Map.of(1L, row(1, Status.Confirmed, DECIDED.plusSeconds(1)), 2L, row(2, Status.Pending, null)),
                List.of(failed));
        assertEquals(FAIL, report.conservation());
        assertEquals(FAIL, report.effects());
        assertTrue(report.issues().stream().anyMatch(issue -> issue.contains("application 1")));
        assertTrue(report.issues().stream().anyMatch(issue -> issue.contains("application 2")));
    }

    @Test
    void httpResponseEstablishesObservedEffectWithUnavailableWindowAndPreState() {
        var pending = row(1, Status.Pending, null);
        var confirmed = row(1, Status.Confirmed, DECIDED);
        var http = new Operation("http", APPROVE, 1L, 2, "C1", COMMITTED, "", 1, "HTTP", null, null, confirmed);
        var report = HistoryVerifier.verify(Map.of(1L, pending), Map.of(1L, confirmed), List.of(http));
        assertTrue(report.isPassed());
        assertEquals(PASS, report.conservation());
        assertEquals(PASS, report.effects());
        assertEquals(NOT_VERIFIABLE, report.i5History());
        assertEquals(NOT_VERIFIABLE, report.i6History());
    }

    @Test
    void rejectsEndExclusiveAndInactiveCommitEvidence() {
        var pending = row(1, Status.Pending, null);
        var confirmed = row(1, Status.Confirmed, DECIDED);
        for (var window : List.of(new WindowEvidence(1, DECIDED, CREATED, DECIDED, true),
                new WindowEvidence(1, DECIDED, CREATED, CREATED.plusSeconds(60), false))) {
            var commit = new Operation("closed", APPROVE, 1L, 2, "C1", COMMITTED, "", 1, "COMMIT", window, pending, confirmed);
            var before = Map.of(1L, pending);
            var report = HistoryVerifier.verify(before, Map.of(1L, confirmed), List.of(commit));
            assertEquals(FAIL, report.i5History());
            assertEquals(PASS, report.i6History());
            var reject = new Operation("closed", APPROVE, 1L, 2, "C1", BUSINESS_REJECTED, "WINDOW_CLOSED",
                    1, "CHECK", window, pending, null);
            assertEquals(PASS, HistoryVerifier.verify(before, before, List.of(reject)).i5History());
        }
    }

    @Test
    void terminalStateAndDropAuditCannotBeRewritten() {
        var old = row(1, Status.Confirmed, DECIDED);
        var badDrop = row(1, Status.Dropped, DECIDED.plusSeconds(1));
        var report = HistoryVerifier.verify(Map.of(1L, old), Map.of(1L, badDrop), List.of(commit("drop", DROP, old, badDrop)));
        assertEquals(FAIL, report.i6History());

        var accepted = row(1, Status.Confirmed, DECIDED);
        var resurrected = HistoryVerifier.verify(Map.of(1L, badDrop), Map.of(1L, accepted),
                List.of(commit("approve", APPROVE, badDrop, accepted)));
        assertEquals(FAIL, resurrected.i6History());
        assertEquals(FAIL, resurrected.conservation());
    }

    @Test
    void batchReplayUsesRecordedPositionsAndRequiresConfirmedPhysicalCommit() {
        var pending = row(1, Status.Pending, null);
        var confirmed = row(1, Status.Confirmed, DECIDED);
        var apply = commit("new", APPLY, null, pending);
        var approve = commit("decide", APPROVE, pending, confirmed);
        var actual = Map.of(1L, confirmed);
        var good = List.of(member(approve, 2, HistoryVerifier.BatchStatus.COMMITTED),
                member(apply, 1, HistoryVerifier.BatchStatus.COMMITTED));
        assertTrue(HistoryVerifier.verify(Map.of(), actual, good).isPassed());
        var reverse = List.of(member(approve, 1, HistoryVerifier.BatchStatus.COMMITTED),
                member(apply, 2, HistoryVerifier.BatchStatus.COMMITTED));
        assertEquals(FAIL, HistoryVerifier.verify(Map.of(), actual, reverse).i6History());
        var falseCommit = List.of(member(approve, 2, HistoryVerifier.BatchStatus.ROLLED_BACK),
                member(apply, 1, HistoryVerifier.BatchStatus.ROLLED_BACK));
        assertEquals(FAIL, HistoryVerifier.verify(Map.of(), actual, falseCommit).effects());
    }

    private static Operation member(Operation op, int position, HistoryVerifier.BatchStatus state) {
        return new Operation(op.opId(), op.action(), op.applicationId(), op.studentId(), op.courseId(),
                op.outcome(), op.errorOrSqlState(), op.durationNanos(), op.stage(), op.window(), op.before(),
                op.after(), new HistoryVerifier.Batch(5, position, 2, state));
    }

    private static ApplicationRow row(long id, Status status, Instant decided) {
        return new ApplicationRow(id, 2, "C" + id, status, CREATED, decided, decided == null ? null : 1L);
    }

    private static Operation commit(String id, HistoryVerifier.Action action, ApplicationRow before, ApplicationRow after) {
        return new Operation(id, action, after.applicationId(), after.studentId(), after.courseId(),
                COMMITTED, "", 1, "COMMIT", OPEN, before, after);
    }
}
