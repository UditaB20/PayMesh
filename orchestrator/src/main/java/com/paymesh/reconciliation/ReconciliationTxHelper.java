package com.paymesh.reconciliation;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.paymesh.core.AttemptStatus;
import com.paymesh.core.OutcomeCategory;
import com.paymesh.core.PaymentEvents;
import com.paymesh.core.RefundTicket;
import com.paymesh.core.SettlementRules;
import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;
import com.paymesh.persistence.PaymentAttemptRepository;
import com.paymesh.persistence.PaymentRepository;
import com.paymesh.psp.PspId;
import com.paymesh.psp.StatusInquiryResult;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** TX-A and TX-B of the lease-based reconciler. Both are short and perform no IO other than JDBC. */
@Component
public class ReconciliationTxHelper {

    /** What TX-B did with one inquiry result. */
    public enum Result { CAPTURED, HARD_DECLINED, NO_CHARGE, RETRY_SCHEDULED, EXHAUSTED, STALE }

    public record Applied(Result result, Optional<RefundTicket> refund) {
    }

    private final JdbcClient jdbc;
    private final PaymentRepository payments;
    private final PaymentAttemptRepository attempts;
    private final SettlementRules rules;
    private final PaymentEvents events;
    private final ReconcileProperties props;

    public ReconciliationTxHelper(JdbcClient jdbc, PaymentRepository payments, PaymentAttemptRepository attempts,
                                  SettlementRules rules, PaymentEvents events,
                                  ReconcileProperties props) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.attempts = attempts;
        this.rules = rules;
        this.events = events;
        this.props = props;
    }

    /**
     * TX-A: claim up to {@code batchSize} due ATTEMPT_UNKNOWN attempts with {@code FOR UPDATE SKIP LOCKED}
     * and immediately push their {@code next_reconcile_at} out by the lease. Commits before any PSP call,
     * so no row lock and no connection is held during the inquiry.
     */
    @Transactional
    public List<ClaimedAttempt> claimBatch() {
        return jdbc.sql("""
                        WITH due AS (
                            SELECT id FROM payment_attempts
                             WHERE status = 'ATTEMPT_UNKNOWN' AND next_reconcile_at <= now()
                             ORDER BY next_reconcile_at ASC
                             LIMIT :limit
                             FOR UPDATE SKIP LOCKED)
                        UPDATE payment_attempts a
                           SET next_reconcile_at = now() + make_interval(secs => :lease), updated_at = now()
                          FROM due
                         WHERE a.id = due.id
                        RETURNING a.id, a.payment_id, a.psp_id, a.psp_attempt_key, a.reconcile_retries,
                                  a.next_reconcile_at""")
                .param("limit", props.batchSize())
                .param("lease", RefundTxHelper.seconds(props.lease()))
                .query((rs, n) -> new ClaimedAttempt(rs.getObject("id", UUID.class),
                        rs.getObject("payment_id", UUID.class), PspId.valueOf(rs.getString("psp_id")),
                        rs.getString("psp_attempt_key"), rs.getInt("reconcile_retries"),
                        rs.getObject("next_reconcile_at", OffsetDateTime.class)))
                .list();
    }

    /**
     * TX-B: apply one inquiry outcome. Locks the payment, then the attempt, and drops the result if the
     * attempt is no longer the one we leased (a webhook or another path settled it, or our lease expired
     * and another worker re-claimed it).
     */
    @Transactional
    public Applied applyReconciliationResult(ClaimedAttempt claim, StatusInquiryResult inquiry) {
        Payment payment = payments.lockById(claim.paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(claim.attemptId()).orElseThrow();
        boolean stillOurs = attempt.getStatus() == AttemptStatus.ATTEMPT_UNKNOWN
                && claim.leaseUntil().toInstant().equals(attempt.getNextReconcileAt());
        if (!stillOurs) {
            return new Applied(Result.STALE, Optional.empty());
        }
        return switch (inquiry.status()) {
            case CAPTURED -> {
                SettlementRules.Outcome outcome = rules.confirmCapture(payment, attempt, inquiry.pspTransactionId(),
                        null, null);
                yield new Applied(Result.CAPTURED, outcome.refund());
            }
            case HARD_DECLINED -> {
                rules.confirmNoCharge(payment, attempt, true, inquiry.declineCode(), inquiry.pspTransactionId(), null);
                yield new Applied(Result.HARD_DECLINED, Optional.empty());
            }
            case FAILED, NOT_FOUND -> {
                rules.confirmNoCharge(payment, attempt, false,
                        inquiry.status() == StatusInquiryResult.Status.NOT_FOUND
                                ? "reconcile_not_found" : inquiry.declineCode(),
                        inquiry.pspTransactionId(), null);
                yield new Applied(Result.NO_CHARGE, Optional.empty());
            }
            case UNKNOWN -> scheduleRetry(payment, attempt);
        };
    }

    private Applied scheduleRetry(Payment payment, PaymentAttempt attempt) {
        int retries = attempt.getReconcileRetries() + 1;
        Duration delay = props.backoffAfter(retries);
        attempt.setReconcileRetries(retries);
        if (delay == null) {
            // RECONCILE_EXHAUSTED: leave the poll index (next_reconcile_at NULL) but stay ATTEMPT_UNKNOWN,
            // so a late webhook can still settle it. Ops is alerted through the event and the metric.
            attempt.setNextReconcileAt(null);
            if (attempt.getOutcomeCategory() == null) {
                attempt.setOutcomeCategory(OutcomeCategory.AMBIGUOUS_TIMEOUT);
            }
            events.reconcileRequired(payment, attempt, "ReconcileExhausted");
            return new Applied(Result.EXHAUSTED, Optional.empty());
        }
        attempt.setNextReconcileAt(Instant.now().plus(delay));
        return new Applied(Result.RETRY_SCHEDULED, Optional.empty());
    }
}
