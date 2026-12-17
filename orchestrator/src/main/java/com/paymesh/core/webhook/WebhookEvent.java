package com.paymesh.core.webhook;

import java.time.Instant;

/**
 * An inbound PSP webhook (after signature verification).
 *
 * @param providerEventId  PSP-unique event id; the deduplication key together with the PSP id
 * @param pspAttemptKey    our {@code psp_attempt_key} (the Idempotency-Key we sent on authorize)
 * @param pspTransactionId the PSP's own transaction id
 * @param eventType        AUTHORIZED, CAPTURED, FAILED or REFUNDED
 * @param eventTimestamp   when the PSP says the event happened (not when it was delivered)
 * @param declineType      HARD or SOFT, for FAILED events
 * @param declineCode      issuer/PSP decline code, for FAILED events
 */
public record WebhookEvent(String providerEventId, String pspAttemptKey, String pspTransactionId, String eventType,
                           Instant eventTimestamp, String declineType, String declineCode) {

    public enum Type { AUTHORIZED, CAPTURED, FAILED, REFUNDED }

    public boolean isValid() {
        return notBlank(providerEventId) && providerEventId.length() <= 128
                && notBlank(pspAttemptKey) && pspAttemptKey.length() <= 128
                && type() != null && eventTimestamp != null;
    }

    public Type type() {
        if (eventType == null) {
            return null;
        }
        try {
            return Type.valueOf(eventType);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
