package com.paymesh.core;

/**
 * Lifecycle of one PSP attempt. {@link AttemptRank} defines the monotonic order webhooks and the
 * reconciler must respect.
 */
public enum AttemptStatus {
    CREATED,
    IN_FLIGHT,
    /** Funds held at the PSP but not yet captured (only ever learnt from a webhook). */
    AUTHORIZED,
    SUCCEEDED,
    HARD_DECLINED,
    FAILED_RETRYABLE,
    ATTEMPT_UNKNOWN,
    VOIDED,
    REFUNDED
}
