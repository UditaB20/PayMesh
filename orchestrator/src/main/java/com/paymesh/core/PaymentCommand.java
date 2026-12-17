package com.paymesh.core;

/** A merchant's payment request, keyed by (merchantId, idempotencyKey). */
public record PaymentCommand(String merchantId, String idempotencyKey, long amountMinor, String currency,
                             String cardBin, String cardToken) {
}
