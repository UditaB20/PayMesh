package com.paymesh.core;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.paymesh.persistence.OutboxWriter;
import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;
import com.paymesh.persistence.PaymentAttemptRepository;
import com.paymesh.persistence.PaymentRepository;
import com.paymesh.psp.PspId;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every database transaction of the payment flow lives here, and nothing here performs IO other than
 * JDBC. Each method is one short transaction (TX-1 "reserve" or TX-2 "finalize/escalate"); the PSP
 * call happens in {@link PaymentOrchestrationService} between them with no connection held.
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

    private final PaymentRepository payments;
    private final PaymentAttemptRepository attempts;
    private final OutboxWriter outbox;
    private final Duration reconcileDelay;

    public PaymentTxHelper(PaymentRepository payments, PaymentAttemptRepository attempts, OutboxWriter outbox,
                           @Value("${paymesh.reconcile.initial-delay:5s}") Duration reconcileDelay) {
        this.payments = payments;
        this.attempts = attempts;
        this.outbox = outbox;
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

    /** TX-1 for a failover attempt (#2, #3) on an existing PROCESSING payment. */
    @Transactional
    public AttemptRef reserveNextAttempt(UUID paymentId, int attemptNumber, PspId psp) {
        return insertAttempt(paymentId, attemptNumber, psp);
    }

    private AttemptRef insertAttempt(UUID paymentId, int attemptNumber, PspId psp) {
        String key = AttemptRef.pspAttemptKey(paymentId, attemptNumber);
        PaymentAttempt attempt = PaymentAttempt.inFlight(paymentId, attemptNumber, psp, key);
        attempts.save(attempt);
        return new AttemptRef(paymentId, attempt.getId(), attemptNumber, psp, key);
    }

    // ------------------------------------------------------------------ TX-2

    /** TX-2: the attempt captured. Attempt SUCCEEDED, payment SUCCEEDED with this winning attempt. */
    @Transactional
    public void finalizeSucceeded(AttemptRef ref, OutcomeCategory category, String pspTransactionId, long latencyMs) {
        PaymentAttempt attempt = updateAttempt(ref, AttemptStatus.SUCCEEDED, category, null, pspTransactionId,
                latencyMs);
        Payment payment = payments.findById(ref.paymentId()).orElseThrow();
        payment.setStatus(PaymentStatus.SUCCEEDED);
        payment.setWinningAttemptId(attempt.getId());
        emitTelemetry(payment, attempt);
        emitStateChanged(payment);
    }

    /** TX-2: hard decline. Attempt HARD_DECLINED, payment DECLINED. No failover follows. */
    @Transactional
    public void finalizeHardDecline(AttemptRef ref, OutcomeCategory category, String declineCode,
                                    String pspTransactionId, long latencyMs) {
        PaymentAttempt attempt = updateAttempt(ref, AttemptStatus.HARD_DECLINED, category, declineCode,
                pspTransactionId, latencyMs);
        Payment payment = payments.findById(ref.paymentId()).orElseThrow();
        payment.setStatus(PaymentStatus.DECLINED);
        emitTelemetry(payment, attempt);
        emitStateChanged(payment);
    }

    /** TX-2: the PSP provably did not charge. Attempt FAILED_RETRYABLE; payment stays PROCESSING. */
    @Transactional
    public void markRetryable(AttemptRef ref, OutcomeCategory category, String declineCode, Long latencyMs) {
        PaymentAttempt attempt = updateAttempt(ref, AttemptStatus.FAILED_RETRYABLE, category, declineCode, null,
                latencyMs);
        emitTelemetry(payments.findById(ref.paymentId()).orElseThrow(), attempt);
    }

    /** TX-2: ambiguous outcome. Attempt ATTEMPT_UNKNOWN, committed BEFORE the status inquiry runs. */
    @Transactional
    public void markUnknown(AttemptRef ref, String declineCode, long latencyMs) {
        PaymentAttempt attempt = updateAttempt(ref, AttemptStatus.ATTEMPT_UNKNOWN,
                OutcomeCategory.AMBIGUOUS_TIMEOUT, declineCode, null, latencyMs);
        emitTelemetry(payments.findById(ref.paymentId()).orElseThrow(), attempt);
    }

    /** All failovers used up (or no PSP left): payment FAILED. No money moved on any attempt. */
    @Transactional
    public void failPayment(UUID paymentId) {
        Payment payment = payments.findById(paymentId).orElseThrow();
        payment.setStatus(PaymentStatus.FAILED);
        emitStateChanged(payment);
    }

    /**
     * Status inquiry also failed: leave the attempt ATTEMPT_UNKNOWN for the reconciliation worker,
     * park the payment in PENDING_RECONCILIATION and emit {@code payment.reconcile.required}.
     */
    @Transactional
    public void escalateToReconciliation(AttemptRef ref) {
        PaymentAttempt attempt = attempts.findById(ref.attemptId()).orElseThrow();
        attempt.setNextReconcileAt(Instant.now().plus(reconcileDelay));
        Payment payment = payments.findById(ref.paymentId()).orElseThrow();
        payment.setStatus(PaymentStatus.PENDING_RECONCILIATION);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("paymentId", payment.getId());
        event.put("attemptId", attempt.getId());
        event.put("pspId", attempt.getPspId().name());
        event.put("pspAttemptKey", attempt.getPspAttemptKey());
        event.put("nextReconcileAt", attempt.getNextReconcileAt().toString());
        outbox.publish(OutboxWriter.PAYMENT_RECONCILE_REQUIRED, payment.getId(), "ReconcileRequired", event);
        emitStateChanged(payment);
    }

    // ------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public PaymentView load(UUID paymentId) {
        Payment payment = payments.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
        return PaymentView.of(payment, attempts.findByPaymentIdOrderByAttemptNumberAsc(paymentId));
    }

    // ------------------------------------------------------------------ internals

    private PaymentAttempt updateAttempt(AttemptRef ref, AttemptStatus status, OutcomeCategory category,
                                         String declineCode, String pspTransactionId, Long latencyMs) {
        PaymentAttempt attempt = attempts.findById(ref.attemptId()).orElseThrow();
        attempt.setStatus(status);
        attempt.setOutcomeCategory(category);
        attempt.setDeclineCode(declineCode);
        attempt.setPspTransactionId(pspTransactionId);
        if (latencyMs != null) {
            attempt.setLatencyMs((int) Math.min(Integer.MAX_VALUE, latencyMs));
        }
        attempt.setNextReconcileAt(null);
        return attempt;
    }

    private void emitTelemetry(Payment payment, PaymentAttempt attempt) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("paymentId", payment.getId());
        event.put("attemptId", attempt.getId());
        event.put("attemptNumber", attempt.getAttemptNumber());
        event.put("pspId", attempt.getPspId().name());
        event.put("cardBin", payment.getCardBin());
        event.put("currency", payment.getCurrency());
        event.put("routingStrategy", payment.getRoutingStrategy());
        event.put("attemptStatus", attempt.getStatus().name());
        event.put("outcomeCategory", attempt.getOutcomeCategory() == null ? null : attempt.getOutcomeCategory().name());
        event.put("declineCode", attempt.getDeclineCode());
        event.put("latencyMs", attempt.getLatencyMs());
        outbox.publish(OutboxWriter.PAYMENT_ATTEMPT_TELEMETRY, payment.getId(), "AttemptCompleted", event);
    }

    private void emitStateChanged(Payment payment) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("paymentId", payment.getId());
        event.put("merchantId", payment.getMerchantId());
        event.put("status", payment.getStatus().name());
        event.put("winningAttemptId", payment.getWinningAttemptId());
        event.put("amountMinor", payment.getAmountMinor());
        event.put("currency", payment.getCurrency());
        outbox.publish(OutboxWriter.PAYMENT_STATE_CHANGED, payment.getId(), "Payment" + camel(payment.getStatus()),
                event);
    }

    private static String camel(PaymentStatus status) {
        StringBuilder out = new StringBuilder();
        for (String part : status.name().split("_")) {
            out.append(part.charAt(0)).append(part.substring(1).toLowerCase());
        }
        return out.toString();
    }
}
