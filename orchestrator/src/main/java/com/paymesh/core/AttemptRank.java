package com.paymesh.core;

/**
 * Monotonic precedence of attempt states:
 * {@code CREATED=1 < IN_FLIGHT=ATTEMPT_UNKNOWN=2 < AUTHORIZED=3 < SUCCEEDED=HARD_DECLINED=FAILED_RETRYABLE=4
 * < VOIDED=REFUNDED=5}.
 *
 * <p>A state change is only ever applied when it moves an attempt to a strictly higher rank, with one
 * deliberate exception: a PSP-confirmed capture overrides a negative rank-4 classification
 * ({@code FAILED_RETRYABLE} / {@code HARD_DECLINED}), because the PSP is telling us money moved and the
 * split-brain safety net must see it.
 */
public final class AttemptRank {

    private AttemptRank() {
    }

    public static int of(AttemptStatus status) {
        return switch (status) {
            case CREATED -> 1;
            case IN_FLIGHT, ATTEMPT_UNKNOWN -> 2;
            case AUTHORIZED -> 3;
            case SUCCEEDED, HARD_DECLINED, FAILED_RETRYABLE -> 4;
            case VOIDED, REFUNDED -> 5;
        };
    }

    /** Whether moving {@code from -> to} is a forward transition that must be applied. */
    public static boolean canTransition(AttemptStatus from, AttemptStatus to) {
        if (from == to) {
            return false;
        }
        if (to == AttemptStatus.SUCCEEDED
                && (from == AttemptStatus.FAILED_RETRYABLE || from == AttemptStatus.HARD_DECLINED)) {
            return true; // capture evidence beats a negative classification
        }
        if (to == AttemptStatus.AUTHORIZED && from == AttemptStatus.ATTEMPT_UNKNOWN) {
            // An authorization is not a capture: the outcome is still unknown, so the attempt stays
            // in the reconciler's queue rather than leaving it at rank 3.
            return false;
        }
        return of(to) > of(from);
    }
}
