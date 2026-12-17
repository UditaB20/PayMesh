package com.paymesh.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;
import com.paymesh.persistence.PaymentAttemptRepository;
import com.paymesh.persistence.PaymentRepository;
import com.paymesh.psp.PspId;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every database transaction of the synchronous payment flow lives here, and nothing here performs IO
 * other than JDBC. Each method is one short transaction (TX-1 "reserve" or TX-2 "finalize/escalate");
 * the PSP call happens in {@link PaymentOrchestrationService} between them with no connection held.
 *
 * <p>Since Milestone 2 webhooks and the reconciler can settle an attempt concurrently with the request
 * thread. Every TX-2 therefore locks the payment row, then the attempt row, applies its outcome only if
 * it is a forward transition ({@link AttemptRank}), and returns the attempt's resulting status so the
 * request thread can follow whatever actually happened.
 */
@Component
public class PaymentTxHelper {

    /** Result of TX-1 for a new merchant request. */
    public sealed interface Reservation {
    }

    /** This request created the payment; the caller must now execute {@code attempt}. */
    public record Created(AttemptRef attempt) implements Reservation {
    }

    /** The (merchant, key) pair already existed: replay or report its current state. */
    public record Existing(PaymentView payment) implements Reservation {
    }

    /** What a TX-2 left behind: the attempt's status after the TX, plus a refund this TX must execute. */
    public record Settled(AttemptStatus attemptStatus, Optional<RefundTicket> refund) {
    }

    private final PaymentRepository payments;
    private final PaymentAttemptRepository attempts;
    private final PaymentEvents events;
    private final SettlementRules rules;
    private final Duration reconcileDelay;

    public PaymentTxHelper(PaymentRepository payments, PaymentAttemptRepository attempts, PaymentEvents events,
                           SettlementRules rules,
                           @Value("${paymesh.reconcile.initial-delay:5s}") Duration reconcileDelay) {
        this.payments = payments;
        this.attempts = attempts;
        this.events = events;
        this.rules = rules;
        this.reconcileDelay = reconcileDelay;
    }

    // ------------------------------------------------------------------ TX-1

    /**
     * TX-1: idempotently create the payment (PROCESSING) and attempt #1 (IN_FLIGHT). Concurrent
     * duplicates serialize on the unique constraint; exactly one of them gets {@link Created}.
     */
    @Transactional
    public Reservation reservePayment(PaymentCommand cmd, PspId firstPsp, String routingStrategy) {
        UUID paymentId = UUID.randomUUID();
        int inserted = payments.insertIfAbsent(paymentId, cmd.merchantId(), cmd.idempotencyKey(),
                cmd.amountMinor(), cmd.currency(), cmd.cardBin(), cmd.cardToken(),
                PaymentStatus.PROCESSING.name(), routingStrategy);
        if (inserted == 0) {
            Payment existing = payments.findByMerchantIdAndMerchantIdempotencyKey(cmd.merchantId(),
                    cmd.idempotencyKey()).orElseThrow();
            return new Existing(PaymentView.of(existing,
                    attempts.findByPaymentIdOrderByAttemptNumberAsc(existing.getId())));
        }
        return new Created(insertAttempt(paymentId, 1, firstPsp));
    }

    /**
     * TX-1 for a failover attempt (#2, #3). Returns empty if the payment is no longer PROCESSING, e.g.
     * because a webhook already reported a capture on an earlier attempt: no new charge is started then.
     */
    @Transactional
    public Optional<AttemptRef> reserveNextAttempt(UUID paymentId, int attemptNumber, PspId psp) {
        Payment payment = payments.lockById(paymentId).orElseThrow();
        if (payment.getStatus() != PaymentStatus.PROCESSING) {
            return Optional.empty();
        }
        return Optional.of(insertAttempt(paymentId, attemptNumber, psp));
    }

    private AttemptRef insertAttempt(UUID paymentId, int attemptNumber, PspId psp) {
        String key = AttemptRef.pspAttemptKey(paymentId, attemptNumber);
        PaymentAttempt attempt = PaymentAttempt.inFlight(paymentId, attemptNumber, psp, key);
        attempts.save(attempt);
        return new AttemptRef(paymentId, attempt.getId(), attemptNumber, psp, key);
    }

    // ------------------------------------------------------------------ TX-2

    /**
     * TX-2: the attempt captured. Goes through {@link SettlementRules#confirmCapture}, which makes it the
     * winner, or (if another attempt already won) hands back a refund ticket for it.
     */
    @Transactional
    public Settled finalizeSucceeded(AttemptRef ref, OutcomeCategory category, String pspTransactionId, long latencyMs) {
        Payment payment = payments.lockById(ref.paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(ref.attemptId()).orElseThrow();
        SettlementRules.Outcome outcome = rules.confirmCapture(payment, attempt, pspTransactionId, category, latencyMs);
        return new Settled(attempt.getStatus(), outcome.refund());
    }

    /** TX-2: hard decline. Attempt HARD_DECLINED and, if still PROCESSING, payment DECLINED. */
    @Transactional
    public Settled finalizeHardDecline(AttemptRef ref, OutcomeCategory category, String declineCode,
                                       String pspTransactionId, long latencyMs) {
        Payment payment = payments.lockById(ref.paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(ref.attemptId()).orElseThrow();
        if (AttemptRank.canTransition(attempt.getStatus(), AttemptStatus.HARD_DECLINED)) {
            applyOutcome(attempt, AttemptStatus.HARD_DECLINED, category, declineCode, pspTransactionId, latencyMs);
            events.attemptTelemetry(payment, attempt);
        }
        if (attempt.getStatus() == AttemptStatus.HARD_DECLINED) {
            declineIfOpen(payment);
        }
        return new Settled(attempt.getStatus(), Optional.empty());
    }

    /** TX-2: the PSP provably did not charge. Attempt FAILED_RETRYABLE; payment stays PROCESSING. */
    @Transactional
    public Settled markRetryable(AttemptRef ref, OutcomeCategory category, String declineCode, Long latencyMs) {
        Payment payment = payments.lockById(ref.paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(ref.attemptId()).orElseThrow();
        if (AttemptRank.canTransition(attempt.getStatus(), AttemptStatus.FAILED_RETRYABLE)) {
            applyOutcome(attempt, AttemptStatus.FAILED_RETRYABLE, category, declineCode, null, latencyMs);
            events.attemptTelemetry(payment, attempt);
        }
        return new Settled(attempt.getStatus(), Optional.empty());
    }

    /**
     * TX-2: ambiguous outcome. Attempt ATTEMPT_UNKNOWN, committed BEFORE the status inquiry runs, and
     * {@code payment.reconcile.required} (AttemptUnknown) is emitted. An attempt that a webhook only
     * AUTHORIZED is still unknown from the request thread's point of view, so it moves back to
     * ATTEMPT_UNKNOWN here; anything a webhook already settled for good is left alone.
     */
    @Transactional
    public Settled markUnknown(AttemptRef ref, String declineCode, long latencyMs) {
        Payment payment = payments.lockById(ref.paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(ref.attemptId()).orElseThrow();
        AttemptStatus current = attempt.getStatus();
        if (current == AttemptStatus.IN_FLIGHT || current == AttemptStatus.AUTHORIZED) {
            applyOutcome(attempt, AttemptStatus.ATTEMPT_UNKNOWN, OutcomeCategory.AMBIGUOUS_TIMEOUT, declineCode, null,
                    latencyMs);
            events.attemptTelemetry(payment, attempt);
            events.reconcileRequired(payment, attempt, "AttemptUnknown");
        }
        return new Settled(attempt.getStatus(), Optional.empty());
    }

    /** All failovers used up (or no PSP left): payment FAILED, unless someone else settled it meanwhile. */
    @Transactional
    public void failPayment(UUID paymentId) {
        Payment payment = payments.lockById(paymentId).orElseThrow();
        if (payment.getStatus() == PaymentStatus.PROCESSING) {
            payment.setStatus(PaymentStatus.FAILED);
            events.stateChanged(payment);
        }
    }

    /** A webhook hard-declined the attempt while the request thread was still working on it. */
    @Transactional
    public void declinePaymentIfOpen(UUID paymentId) {
        declineIfOpen(payments.lockById(paymentId).orElseThrow());
    }

    /**
     * Status inquiry also failed: leave the attempt ATTEMPT_UNKNOWN for the reconciliation worker, park
     * the payment in PENDING_RECONCILIATION and emit {@code payment.reconcile.required}. If a webhook
     * settled the attempt in the meantime nothing is parked; the caller follows the returned status.
     */
    @Transactional
    public Settled escalateToReconciliation(AttemptRef ref) {
        Payment payment = payments.lockById(ref.paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(ref.attemptId()).orElseThrow();
        if (attempt.getStatus() != AttemptStatus.ATTEMPT_UNKNOWN) {
            return new Settled(attempt.getStatus(), Optional.empty());
        }
        attempt.setNextReconcileAt(Instant.now().plus(reconcileDelay));
        if (payment.getStatus() == PaymentStatus.PROCESSING) {
            payment.setStatus(PaymentStatus.PENDING_RECONCILIATION);
            events.stateChanged(payment);
        }
        events.reconcileRequired(payment, attempt, "ReconcileRequired");
        return new Settled(AttemptStatus.ATTEMPT_UNKNOWN, Optional.empty());
    }

    // ------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public PaymentView load(UUID paymentId) {
        Payment payment = payments.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
        return PaymentView.of(payment, attempts.findByPaymentIdOrderByAttemptNumberAsc(paymentId));
    }

    // ------------------------------------------------------------------ internals

    private void declineIfOpen(Payment payment) {
        if (payment.getStatus() == PaymentStatus.PROCESSING || payment.getStatus() == PaymentStatus.PENDING_RECONCILIATION) {
            payment.setStatus(PaymentStatus.DECLINED);
            events.stateChanged(payment);
        }
    }

    private static void applyOutcome(PaymentAttempt attempt, AttemptStatus status, OutcomeCategory category,
                                     String declineCode, String pspTransactionId, Long latencyMs) {
        attempt.setStatus(status);
        attempt.setOutcomeCategory(category);
        attempt.setDeclineCode(declineCode);
        attempt.setPspTransactionId(pspTransactionId);
        if (latencyMs != null) {
            attempt.setLatencyMs((int) Math.min(Integer.MAX_VALUE, latencyMs));
        }
        attempt.setNextReconcileAt(null);
    }
}
