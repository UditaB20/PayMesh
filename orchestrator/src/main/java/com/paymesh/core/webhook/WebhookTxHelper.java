package com.paymesh.core.webhook;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

import com.paymesh.core.AttemptRank;
import com.paymesh.core.AttemptStatus;
import com.paymesh.core.PaymentEvents;
import com.paymesh.core.RefundTicket;
import com.paymesh.core.SettlementRules;
import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;
import com.paymesh.persistence.PaymentAttemptRepository;
import com.paymesh.persistence.PaymentRepository;
import com.paymesh.psp.PspId;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotent, monotonic webhook processing in ONE short transaction: the dedup INSERT and the state change
 * commit together, so an event can never be marked processed without its effect (or vice versa).
 */
@Component
public class WebhookTxHelper {

    public enum Disposition {
        /** The (psp_id, provider_event_id) pair was already processed: nothing done. */
        DUPLICATE,
        /** The event moved the attempt (and possibly the payment) forward. */
        APPLIED,
        /** The event is older than the attempt's current state (e.g. AUTHORIZED after CAPTURED). */
        IGNORED_REGRESSION,
        /** The attempt is already in this rank (e.g. CAPTURED via the synchronous response). */
        IGNORED_SAME_RANK,
        /** No attempt with that psp_attempt_key on this PSP. */
        UNKNOWN_ATTEMPT,
        /** A capture on a non-winning attempt: a compensating refund was requested. */
        REFUND_TRIGGERED
    }

    public record Result(Disposition disposition, Optional<RefundTicket> refund) {
    }

    private record AttemptKey(UUID attemptId, UUID paymentId) {
    }

    private final JdbcClient jdbc;
    private final PaymentRepository payments;
    private final PaymentAttemptRepository attempts;
    private final SettlementRules rules;
    private final PaymentEvents events;

    public WebhookTxHelper(JdbcClient jdbc, PaymentRepository payments, PaymentAttemptRepository attempts,
                           SettlementRules rules, PaymentEvents events) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.attempts = attempts;
        this.rules = rules;
        this.events = events;
    }

    @Transactional
    public Result process(PspId psp, WebhookEvent event) {
        // 1. Dedup. A concurrent duplicate blocks on the PK until we commit, then does nothing.
        int inserted = jdbc.sql("""
                        INSERT INTO processed_webhooks (psp_id, provider_event_id, event_type, event_timestamp)
                        VALUES (:psp, :eventId, :type, :ts)
                        ON CONFLICT (psp_id, provider_event_id) DO NOTHING""")
                .param("psp", psp.name())
                .param("eventId", event.providerEventId())
                .param("type", event.eventType())
                .param("ts", Timestamp.from(event.eventTimestamp()))
                .update();
        if (inserted == 0) {
            return new Result(Disposition.DUPLICATE, Optional.empty());
        }

        // 2. Locate the attempt with a plain projection, then lock payment -> attempt (global lock order).
        //    The attempt entity must NOT be loaded before its row lock: Hibernate would keep that pre-lock
        //    snapshot in the persistence context, and the flush would overwrite a state another transaction
        //    committed in between (a lost update that looks like a state regression).
        Optional<AttemptKey> found = jdbc.sql("""
                        SELECT id, payment_id FROM payment_attempts WHERE psp_attempt_key = :key AND psp_id = :psp""")
                .param("key", event.pspAttemptKey())
                .param("psp", psp.name())
                .query((rs, n) -> new AttemptKey(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class)))
                .optional();
        if (found.isEmpty()) {
            record(psp, event, null, Disposition.UNKNOWN_ATTEMPT);
            return new Result(Disposition.UNKNOWN_ATTEMPT, Optional.empty());
        }
        Payment payment = payments.lockById(found.get().paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(found.get().attemptId()).orElseThrow();

        // 3. Monotonic state rank.
        Result result = apply(payment, attempt, event);
        record(psp, event, attempt, result.disposition());
        return result;
    }

    private Result apply(Payment payment, PaymentAttempt attempt, WebhookEvent event) {
        AttemptStatus current = attempt.getStatus();
        return switch (event.type()) {
            case AUTHORIZED -> {
                if (!AttemptRank.canTransition(current, AttemptStatus.AUTHORIZED)) {
                    yield ignored(current, AttemptStatus.AUTHORIZED);
                }
                attempt.setStatus(AttemptStatus.AUTHORIZED);
                attempt.setPspTransactionId(event.pspTransactionId());
                events.attemptTelemetry(payment, attempt);
                yield new Result(Disposition.APPLIED, Optional.empty());
            }
            case CAPTURED -> {
                if (!AttemptRank.canTransition(current, AttemptStatus.SUCCEEDED) && current != AttemptStatus.SUCCEEDED) {
                    yield ignored(current, AttemptStatus.SUCCEEDED); // already REFUNDED / VOIDED
                }
                SettlementRules.Outcome outcome = rules.confirmCapture(payment, attempt, event.pspTransactionId(),
                        null, null);
                if (outcome.refund().isPresent()) {
                    yield new Result(Disposition.REFUND_TRIGGERED, outcome.refund());
                }
                yield new Result(outcome.attemptChanged() ? Disposition.APPLIED : Disposition.IGNORED_SAME_RANK,
                        Optional.empty());
            }
            case FAILED -> {
                boolean hard = "HARD".equalsIgnoreCase(event.declineType());
                AttemptStatus target = hard ? AttemptStatus.HARD_DECLINED : AttemptStatus.FAILED_RETRYABLE;
                if (!rules.confirmNoCharge(payment, attempt, hard, event.declineCode(), event.pspTransactionId(),
                        null)) {
                    yield ignored(current, target);
                }
                yield new Result(Disposition.APPLIED, Optional.empty());
            }
            case REFUNDED -> {
                if (!AttemptRank.canTransition(current, AttemptStatus.REFUNDED)) {
                    yield ignored(current, AttemptStatus.REFUNDED);
                }
                attempt.setStatus(AttemptStatus.REFUNDED);
                attempt.setNextReconcileAt(null);
                events.attemptTelemetry(payment, attempt);
                yield new Result(Disposition.APPLIED, Optional.empty());
            }
        };
    }

    private static Result ignored(AttemptStatus current, AttemptStatus target) {
        Disposition d = AttemptRank.of(target) == AttemptRank.of(current) || current == target
                ? Disposition.IGNORED_SAME_RANK : Disposition.IGNORED_REGRESSION;
        return new Result(d, Optional.empty());
    }

    private void record(PspId psp, WebhookEvent event, PaymentAttempt attempt, Disposition disposition) {
        jdbc.sql("""
                        UPDATE processed_webhooks SET payment_attempt_id = :attemptId, disposition = :disposition
                         WHERE psp_id = :psp AND provider_event_id = :eventId""")
                .param("attemptId", attempt == null ? null : attempt.getId(), java.sql.Types.OTHER)
                .param("disposition", disposition.name())
                .param("psp", psp.name())
                .param("eventId", event.providerEventId())
                .update();
    }
}
