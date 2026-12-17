package com.paymesh.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.paymesh.core.PaymentView;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentResponse(
        UUID paymentId,
        String status,
        long amountMinor,
        String currency,
        UUID winningAttemptId,
        String routingStrategy,
        Instant createdAt,
        Instant updatedAt,
        List<Attempt> attempts) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Attempt(
            UUID attemptId,
            int attemptNumber,
            String pspId,
            String pspAttemptKey,
            String pspTransactionId,
            String status,
            String outcomeCategory,
            String declineCode,
            Integer latencyMs,
            Instant nextReconcileAt) {
    }

    static PaymentResponse of(PaymentView v) {
        return new PaymentResponse(v.id(), v.status().name(), v.amountMinor(), v.currency(), v.winningAttemptId(),
                v.routingStrategy(), v.createdAt(), v.updatedAt(),
                v.attempts().stream().map(a -> new Attempt(a.id(), a.attemptNumber(), a.pspId(), a.pspAttemptKey(),
                        a.pspTransactionId(), a.status().name(),
                        a.outcomeCategory() == null ? null : a.outcomeCategory().name(), a.declineCode(),
                        a.latencyMs(), a.nextReconcileAt())).toList());
    }
}
