package com.paymesh.core;

import java.util.UUID;

import com.paymesh.psp.PspId;

/**
 * Proof that this caller won the {@code INSERT ... ON CONFLICT (duplicate_attempt_id) DO NOTHING} race
 * and therefore owns the compensating refund for {@code duplicateAttemptId}. Created inside a short
 * transaction; the PSP refund call happens after that transaction commits.
 */
public record RefundTicket(UUID refundId, UUID paymentId, UUID duplicateAttemptId, PspId psp, String pspAttemptKey,
                           long amountMinor, String reason) {

    /** Idempotency-Key for {@code POST /psp/{pspId}/refunds}: stable across retries and restarts. */
    public String idempotencyKey() {
        return "refund:" + duplicateAttemptId;
    }
}
