package com.paymesh.core;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;

/** Read model of a payment and its ordered attempt history, detached from any transaction. */
public record PaymentView(
        UUID id,
        String merchantId,
        String idempotencyKey,
        long amountMinor,
        String currency,
        String cardBin,
        String cardToken,
        PaymentStatus status,
        UUID winningAttemptId,
        String routingStrategy,
        Instant createdAt,
        Instant updatedAt,
        List<AttemptView> attempts) {

    public record AttemptView(
            UUID id,
            int attemptNumber,
            String pspId,
            String pspAttemptKey,
            String pspTransactionId,
            AttemptStatus status,
            OutcomeCategory outcomeCategory,
            String declineCode,
            Integer latencyMs,
            Instant nextReconcileAt,
            Instant createdAt) {

        static AttemptView of(PaymentAttempt a) {
            return new AttemptView(a.getId(), a.getAttemptNumber(), a.getPspId().name(), a.getPspAttemptKey(),
                    a.getPspTransactionId(), a.getStatus(), a.getOutcomeCategory(), a.getDeclineCode(),
                    a.getLatencyMs(), a.getNextReconcileAt(), a.getCreatedAt());
        }
    }

    static PaymentView of(Payment p, List<PaymentAttempt> attempts) {
        return new PaymentView(p.getId(), p.getMerchantId(), p.getMerchantIdempotencyKey(), p.getAmountMinor(),
                p.getCurrency(), p.getCardBin(), p.getCardToken(), p.getStatus(), p.getWinningAttemptId(),
                p.getRoutingStrategy(), p.getCreatedAt(), p.getUpdatedAt(),
                attempts.stream().map(AttemptView::of).toList());
    }

    public boolean samePayloadAs(PaymentCommand cmd) {
        return amountMinor == cmd.amountMinor()
                && currency.equals(cmd.currency())
                && cardBin.equals(cmd.cardBin())
                && cardToken.equals(cmd.cardToken());
    }
}
