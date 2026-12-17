package com.paymesh.reconciliation;

import java.time.OffsetDateTime;
import java.util.UUID;

import com.paymesh.psp.PspId;

/**
 * An ATTEMPT_UNKNOWN row claimed by TX-A. {@code leaseUntil} is the exact {@code next_reconcile_at}
 * TX-A wrote; TX-B only applies its result if the row still carries it (fencing token).
 */
public record ClaimedAttempt(UUID attemptId, UUID paymentId, PspId psp, String pspAttemptKey, int reconcileRetries,
                             OffsetDateTime leaseUntil) {
}
