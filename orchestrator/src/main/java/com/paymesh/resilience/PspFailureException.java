package com.paymesh.resilience;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;

/** Recorded as the error of a failed PSP call; never thrown. */
public final class PspFailureException extends RuntimeException {

    public PspFailureException(PspId psp, OutcomeCategory outcome) {
        super(psp + " " + outcome, null, false, false);
    }
}
