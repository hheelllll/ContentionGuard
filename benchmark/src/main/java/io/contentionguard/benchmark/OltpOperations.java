package io.contentionguard.benchmark;

import io.contentionguard.common.ApiDtos.Decision;
import io.contentionguard.server.exception.ApiFailure;
import io.contentionguard.server.repository.ApplicationRepository;
import io.contentionguard.server.transaction.JdbcTransactions;
import io.contentionguard.server.transaction.JdbcTransactions.Observation;
import io.contentionguard.server.service.SelectionService;
import io.contentionguard.verifier.HistoryVerifier.*;

import java.sql.SQLException;
import java.util.List;

final class OltpOperations {
    enum Kind {
        APPLY, APPROVE, REJECT, DROP, READ_APPLICATIONS, READ_COURSE, READ_STATISTICS;

        boolean read() { return ordinal() >= READ_APPLICATIONS.ordinal(); }
    }

    record Request(String id, Kind kind, long student, String course, Long application) {}

    record Result(Request request, Observation<Object> observation) {
        boolean committed() { return observation.failure() == null; }

        String outcome() {
            return switch (observation.failure()) {
                case null -> request.kind().read() ? "READ_OK" : "COMMITTED";
                case ApiFailure ignored -> "BUSINESS_REJECTED";
                case JdbcTransactions.Exhausted ignored -> "RETRY_EXHAUSTED";
                case JdbcTransactions.BatchFailure failure -> failure.getMessage();
                default -> JdbcTransactions.queueFull(observation.failure()) ? "QUEUE_FULL" : "ERROR";
            };
        }

        String reason() {
            return switch (observation.failure()) {
                case null -> "";
                case ApiFailure failure -> failure.code().name();
                case JdbcTransactions.Exhausted failure -> failure.reason();
                case SQLException failure -> failure.getSQLState();
                default -> observation.failure().getClass().getSimpleName();
            };
        }

        Long applicationId() {
            var last = lastAttempt();
            return last != null && last.after() != null ? Long.valueOf(last.after().id()) : request.application();
        }

        JdbcTransactions.AttemptData lastAttempt() {
            return observation.attempts().isEmpty() ? null : observation.attempts().getLast();
        }

        Operation history() {
            var last = lastAttempt();
            var window = last == null ? null : last.window();
            var outcome = switch (outcome()) {
                case "COMMITTED" -> Outcome.COMMITTED;
                case "BUSINESS_REJECTED" -> Outcome.BUSINESS_REJECTED;
                case "UNKNOWN_COMMIT_OUTCOME" -> Outcome.UNKNOWN_COMMIT_OUTCOME;
                default -> switch (reason()) {
                    case "40001", "SERIALIZATION_FAILURE" -> Outcome.SERIALIZATION_FAILURE;
                    case "40P01", "DEADLOCK" -> Outcome.DEADLOCK;
                    case null, default -> Outcome.ERROR;
                };
            };
            var member = last == null ? null : last.batch();
            return new Operation(request.id(), Action.valueOf(request.kind().name()), applicationId(), request.student(),
                    request.course(), outcome, reason(), observation.durationNanos(), last == null ? "" : last.stage().name(),
                    window == null ? null : new WindowEvidence(window.periodId(), window.checked(), window.start(),
                            window.end(), window.active()),
                    last == null ? null : historyRow(last.before()), last == null ? null : historyRow(last.after()),
                    member == null ? null : new Batch(member.batch().id(), member.position(), member.batch().size(),
                            BatchStatus.valueOf(member.batch().outcome().name())));
        }

        private static ApplicationRow historyRow(ApplicationRepository.State row) {
            return row == null ? null : new ApplicationRow(row.id(), row.student(), row.course(), row.status(),
                    row.createdAt(), row.decidedAt(), row.decidedBy());
        }
    }

    private final JdbcTransactions transactions;
    private final SelectionService service;
    private final long admin;

    OltpOperations(JdbcTransactions transactions, long admin) {
        this.transactions = transactions;
        service = new SelectionService(transactions);
        this.admin = admin;
    }

    Result execute(Request request) {
        return new Result(request, transactions.observe(() -> switch (request.kind()) {
            case APPROVE -> service.decide(admin, request.application(), Decision.APPROVE);
            case REJECT -> service.decide(admin, request.application(), Decision.REJECT);
            case APPLY -> service.apply(request.student(), request.course());
            case DROP -> service.drop(request.student(), request.application());
            case READ_APPLICATIONS -> service.applications(request.student(), null, null);
            case READ_COURSE -> service.course(request.course());
            case READ_STATISTICS -> service.statistics(List.of(request.course()));
        }));
    }
}
