package com.paymesh.simulator;

import java.time.Instant;

/** The JSON body of a simulator webhook. Signed as raw bytes with HMAC-SHA256 into {@code X-Signature}. */
public record WebhookEvent(String providerEventId, String pspId, String pspAttemptKey, String pspTransactionId,
                           String eventType, Instant eventTimestamp, Long amountMinor, String declineType,
                           String declineCode) {
}
