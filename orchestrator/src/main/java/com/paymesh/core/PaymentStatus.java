package com.paymesh.core;

public enum PaymentStatus {
    PROCESSING,
    SUCCEEDED,
    DECLINED,
    FAILED,
    PENDING_RECONCILIATION;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == DECLINED || this == FAILED;
    }
}
