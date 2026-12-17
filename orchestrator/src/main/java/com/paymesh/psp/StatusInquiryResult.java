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

    /**
     * Maps a status-inquiry HTTP response. Only an explicit NOT_FOUND (404 or body) or an explicit
     * failure/decline lets the caller fail over. Everything else, including PENDING, PROCESSING,
     * AUTHORIZED, any 5xx or an unreadable body, is {@link Status#UNKNOWN}: money may still move.
     */
    public static StatusInquiryResult fromResponse(int httpStatus, PspAuthorizeResponse body) {
        if (httpStatus == 404) {
            return new StatusInquiryResult(Status.NOT_FOUND, null, null);
        }
        if (httpStatus != 200 || body == null || body.status() == null) {
            return unknown();
        }
        return switch (body.status()) {
            case "CAPTURED" -> new StatusInquiryResult(Status.CAPTURED, body.pspTransactionId(), null);
            case "DECLINED" -> new StatusInquiryResult(
                    "HARD".equals(body.declineType()) ? Status.HARD_DECLINED : Status.FAILED,
                    body.pspTransactionId(), body.declineCode());
            case "FAILED" -> new StatusInquiryResult(Status.FAILED, body.pspTransactionId(), body.declineCode());
            case "NOT_FOUND" -> new StatusInquiryResult(Status.NOT_FOUND, null, null);
            default -> unknown(); // PENDING, PROCESSING, AUTHORIZED, anything new
        };
    }
}
