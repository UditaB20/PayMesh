package com.paymesh.core;

import java.util.LinkedHashMap;
import java.util.Map;

import com.paymesh.persistence.OutboxWriter;
import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Builds the outbox events of the payment flow. Must run inside the transaction that made the state
 * change, so the event and the change commit (or roll back) together.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentEvents {

    private final OutboxWriter outbox;

    public PaymentEvents(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    /**
     * {@code payment.attempt.telemetry}: one per attempt outcome. Carries what Milestone 3's bandit needs
     * ({@code pspId}, {@code cardBin}, {@code currency}, {@code outcomeCategory}, {@code latencyMs}).
     */
    public void attemptTelemetry(Payment payment, PaymentAttempt attempt) {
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

    /** {@code payment.state.changed}: one per payment status change, keyed by payment id. */
    public void stateChanged(Payment payment) {
        outbox.publish(OutboxWriter.PAYMENT_STATE_CHANGED, payment.getId(), "Payment" + camel(payment.getStatus().name()),
                paymentBody(payment));
    }

    /** {@code payment.state.changed} for a completed compensating refund (payment status itself unchanged). */
    public void compensatingRefundCompleted(Payment payment, PaymentAttempt refundedAttempt, String refundReference,
                                            String reason) {
        Map<String, Object> event = paymentBody(payment);
        event.put("refundedAttemptId", refundedAttempt.getId());
        event.put("refundedPspId", refundedAttempt.getPspId().name());
        event.put("refundReference", refundReference);
        event.put("reason", reason);
        outbox.publish(OutboxWriter.PAYMENT_STATE_CHANGED, payment.getId(), "CompensatingRefundCompleted", event);
    }

    /**
     * {@code payment.reconcile.required}. {@code eventType} is {@code AttemptUnknown} when an attempt
     * enters ATTEMPT_UNKNOWN, {@code ReconcileRequired} when it is handed to the async reconciler, and
     * {@code ReconcileExhausted} when the reconciler gives up and a human must look.
     */
    public void reconcileRequired(Payment payment, PaymentAttempt attempt, String eventType) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("paymentId", payment.getId());
        event.put("attemptId", attempt.getId());
        event.put("pspId", attempt.getPspId().name());
        event.put("pspAttemptKey", attempt.getPspAttemptKey());
        event.put("paymentStatus", payment.getStatus().name());
        event.put("reconcileRetries", attempt.getReconcileRetries());
        event.put("nextReconcileAt", attempt.getNextReconcileAt() == null ? null : attempt.getNextReconcileAt().toString());
        outbox.publish(OutboxWriter.PAYMENT_RECONCILE_REQUIRED, payment.getId(), eventType, event);
    }

    private static Map<String, Object> paymentBody(Payment payment) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("paymentId", payment.getId());
        event.put("merchantId", payment.getMerchantId());
        event.put("status", payment.getStatus().name());
        event.put("winningAttemptId", payment.getWinningAttemptId());
        event.put("amountMinor", payment.getAmountMinor());
        event.put("currency", payment.getCurrency());
        return event;
    }

    private static String camel(String constant) {
        StringBuilder out = new StringBuilder();
        for (String part : constant.split("_")) {
            out.append(part.charAt(0)).append(part.substring(1).toLowerCase());
        }
        return out.toString();
    }
}
