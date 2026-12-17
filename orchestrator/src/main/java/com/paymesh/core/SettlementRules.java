package com.paymesh.core;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;
import com.paymesh.persistence.PaymentAttemptRepository;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The single place that decides what PSP evidence does to an attempt and its parent payment. Called by
 * all three settlement paths (the request thread's TX-2, the webhook processor and the reconciler's
 * TX-B), always inside a short transaction that already holds the payment row lock and then the attempt
 * row lock. Nothing here performs IO other than JDBC.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class SettlementRules {

    private static final Logger log = LoggerFactory.getLogger(SettlementRules.class);

    public static final String REASON_SPLIT_BRAIN = "SPLIT_BRAIN";
    public static final String REASON_ORPHAN_CAPTURE = "ORPHAN_CAPTURE";

    private final PaymentAttemptRepository attempts;
    private final PaymentEvents events;
    private final JdbcClient jdbc;
    private final MeterRegistry meters;
    private final Duration refundLease;

    public SettlementRules(PaymentAttemptRepository attempts, PaymentEvents events, JdbcClient jdbc,
                           MeterRegistry meters,
                           @Value("${paymesh.refunds.lease:30s}") Duration refundLease) {
        this.attempts = attempts;
        this.events = events;
        this.jdbc = jdbc;
        this.meters = meters;
        this.refundLease = refundLease;
    }

    /** What applying a piece of PSP evidence did. */
    public record Outcome(boolean attemptChanged, Optional<RefundTicket> refund) {

        static Outcome none() {
            return new Outcome(false, Optional.empty());
        }
    }

    /**
     * The PSP confirmed money moved for {@code attempt}. Moves the attempt to SUCCEEDED (if that is a
     * forward transition) and then applies the payment rule:
     * <ul>
     *   <li>no winner, payment PROCESSING / PENDING_RECONCILIATION: this attempt wins, payment SUCCEEDED;</li>
     *   <li>payment SUCCEEDED with this attempt as winner: nothing to do;</li>
     *   <li>payment SUCCEEDED with another winner: split brain, refund this attempt;</li>
     *   <li>payment FAILED / DECLINED (the merchant was already told no): orphan capture, refund it.</li>
     * </ul>
     */
    public Outcome confirmCapture(Payment payment, PaymentAttempt attempt, String pspTransactionId,
                                  OutcomeCategory category, Long latencyMs) {
        AttemptStatus before = attempt.getStatus();
        boolean changed = false;
        if (AttemptRank.canTransition(before, AttemptStatus.SUCCEEDED)) {
            attempt.setStatus(AttemptStatus.SUCCEEDED);
            attempt.setPspTransactionId(pspTransactionId);
            if (category != null) {
                attempt.setOutcomeCategory(category);
            }
            attempt.setDeclineCode(null);
            if (latencyMs != null) {
                attempt.setLatencyMs((int) Math.min(Integer.MAX_VALUE, latencyMs));
            }
            attempt.setNextReconcileAt(null);
            changed = true;
            events.attemptTelemetry(payment, attempt);
        } else if (before != AttemptStatus.SUCCEEDED) {
            // Already REFUNDED / VOIDED: a stale capture notice for money we already returned.
            return Outcome.none();
        }

        switch (payment.getStatus()) {
            case PROCESSING, PENDING_RECONCILIATION -> {
                if (payment.getWinningAttemptId() == null) {
                    payment.setStatus(PaymentStatus.SUCCEEDED);
                    payment.setWinningAttemptId(attempt.getId());
                    events.stateChanged(payment);
                    return new Outcome(true, Optional.empty());
                }
                // A winner without SUCCEEDED cannot happen; treat like the SUCCEEDED case.
                return duplicateIfNotWinner(payment, attempt, changed);
            }
            case SUCCEEDED -> {
                return duplicateIfNotWinner(payment, attempt, changed);
            }
            case FAILED, DECLINED -> {
                log.warn("Orphan capture: payment={} is {} but attempt={} on {} captured; refunding",
                        payment.getId(), payment.getStatus(), attempt.getId(), attempt.getPspId());
                return new Outcome(changed, requestRefund(payment, attempt, REASON_ORPHAN_CAPTURE));
            }
        }
        throw new IllegalStateException("unhandled payment status " + payment.getStatus());
    }

    private Outcome duplicateIfNotWinner(Payment payment, PaymentAttempt attempt, boolean changed) {
        if (attempt.getId().equals(payment.getWinningAttemptId())) {
            return new Outcome(changed, Optional.empty());
        }
        log.warn("Split brain: payment={} won by attempt={}, but attempt={} on {} also captured; refunding it",
                payment.getId(), payment.getWinningAttemptId(), attempt.getId(), attempt.getPspId());
        return new Outcome(changed, requestRefund(payment, attempt, REASON_SPLIT_BRAIN));
    }

    /**
     * The PSP confirmed it did NOT charge {@code attempt} (or hard-declined it). Applies the attempt
     * transition if it is forward. When the payment is parked in PENDING_RECONCILIATION waiting on this
     * attempt alone, the payment is finalized FAILED (or DECLINED). A payment still PROCESSING belongs
     * to the request thread, which decides about failover itself.
     */
    public boolean confirmNoCharge(Payment payment, PaymentAttempt attempt, boolean hardDecline, String declineCode,
                                   String pspTransactionId, OutcomeCategory category) {
        AttemptStatus target = hardDecline ? AttemptStatus.HARD_DECLINED : AttemptStatus.FAILED_RETRYABLE;
        if (!AttemptRank.canTransition(attempt.getStatus(), target)) {
            return false;
        }
        attempt.setStatus(target);
        attempt.setDeclineCode(declineCode);
        attempt.setPspTransactionId(pspTransactionId);
        if (category != null) {
            attempt.setOutcomeCategory(category);
        }
        attempt.setNextReconcileAt(null);
        events.attemptTelemetry(payment, attempt);

        if (payment.getStatus() == PaymentStatus.PENDING_RECONCILIATION && !otherAttemptStillUnknown(payment, attempt)) {
            payment.setStatus(hardDecline ? PaymentStatus.DECLINED : PaymentStatus.FAILED);
            events.stateChanged(payment);
        }
        return true;
    }

    private boolean otherAttemptStillUnknown(Payment payment, PaymentAttempt attempt) {
        return attempts.findByPaymentIdOrderByAttemptNumberAsc(payment.getId()).stream()
                .anyMatch(a -> !a.getId().equals(attempt.getId()) && a.getStatus() == AttemptStatus.ATTEMPT_UNKNOWN);
    }

    /**
     * TX-1 of the refund flow. Only the transaction whose INSERT wins the {@code duplicate_attempt_id}
     * unique constraint gets a ticket; every concurrent or later detection of the same duplicate gets
     * nothing. {@code next_retry_at} is a lease that keeps the retry sweeper away while the winner
     * performs the PSP call right after commit.
     */
    private Optional<RefundTicket> requestRefund(Payment payment, PaymentAttempt attempt, String reason) {
        UUID refundId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                        INSERT INTO compensating_refunds (id, payment_id, duplicate_attempt_id, psp_id, amount_minor,
                                                          status, reason, next_retry_at)
                        VALUES (:id, :paymentId, :attemptId, :pspId, :amount, 'REQUESTED', :reason,
                                now() + make_interval(secs => :leaseSeconds))
                        ON CONFLICT (duplicate_attempt_id) DO NOTHING""")
                .param("id", refundId)
                .param("paymentId", payment.getId())
                .param("attemptId", attempt.getId())
                .param("pspId", attempt.getPspId().name())
                .param("amount", payment.getAmountMinor())
                .param("reason", reason)
                .param("leaseSeconds", (double) refundLease.toMillis() / 1000.0)
                .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        meters.counter("paymesh_split_brain_detected", "reason", reason).increment();
        return Optional.of(new RefundTicket(refundId, payment.getId(), attempt.getId(), attempt.getPspId(),
                attempt.getPspAttemptKey(), payment.getAmountMinor(), reason));
    }
}
