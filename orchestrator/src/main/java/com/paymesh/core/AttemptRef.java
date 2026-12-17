package com.paymesh.core;

import java.util.UUID;

import com.paymesh.psp.PspId;

/** Immutable handle to a committed IN_FLIGHT attempt, passed from TX-1 through the IO phase to TX-2. */
public record AttemptRef(UUID paymentId, UUID attemptId, int attemptNumber, PspId psp, String pspAttemptKey) {

    public static String pspAttemptKey(UUID paymentId, int attemptNumber) {
        return paymentId + ":" + attemptNumber;
    }
}
