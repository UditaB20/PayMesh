package com.paymesh.psp;

/** Outcome of the single bounded status inquiry that follows an ambiguous authorize. */
public record StatusInquiryResult(Status status, String pspTransactionId, String declineCode) {

    public enum Status {
        /** The PSP holds a captured charge for this attempt key: money moved. */
        CAPTURED,
        /** The PSP processed it and hard-declined it. */
        HARD_DECLINED,
        /** The PSP processed it and it failed in a retryable way (e.g. soft decline). */
        FAILED,
        /** The PSP never saw the attempt key. Safe to fail over. */
        NOT_FOUND,
        /** The inquiry itself timed out or errored. The truth is still unknown. */
        UNKNOWN
    }

    public static StatusInquiryResult unknown() {
        return new StatusInquiryResult(Status.UNKNOWN, null, null);
    }
}
