package com.paymesh.core;

public enum AttemptStatus {
    CREATED,
    IN_FLIGHT,
    SUCCEEDED,
    HARD_DECLINED,
    FAILED_RETRYABLE,
    ATTEMPT_UNKNOWN,
    VOIDED,
    REFUNDED
}
