package com.paymesh.psp;

/**
 * Hexagonal port for outbound Payment Service Provider (PSP) calls.
 * Implementations must never run inside a database transaction.
 */
public interface PspAdapter {

    /** Provider key matched against {@code paymesh.psp.providers.<PSP_ID>} (simulator, paypal, braintree, square). */
    String providerType();

    PspCallResult authorize(PspId psp, String pspAttemptKey, PspClient.AuthorizePayload payload);

    PspClient.RefundResult refund(PspId psp, String idempotencyKey, String pspAttemptKey, long amountMinor);

    StatusInquiryResult inquire(PspId psp, String pspAttemptKey);
}
