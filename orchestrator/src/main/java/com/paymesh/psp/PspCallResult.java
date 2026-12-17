package com.paymesh.psp;

/**
 * Raw result of one authorize call, before classification. Exactly one of {@code httpStatus} or
 * {@code error} is set.
 */
public record PspCallResult(Integer httpStatus, PspAuthorizeResponse body, Throwable error, long latencyMs) {

    public static PspCallResult response(int httpStatus, PspAuthorizeResponse body, long latencyMs) {
        return new PspCallResult(httpStatus, body, null, latencyMs);
    }

    public static PspCallResult failure(Throwable error, long latencyMs) {
        return new PspCallResult(null, null, error, latencyMs);
    }

    public String pspTransactionId() {
        return body == null ? null : body.pspTransactionId();
    }
}
