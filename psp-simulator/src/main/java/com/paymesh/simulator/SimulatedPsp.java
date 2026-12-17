package com.paymesh.simulator;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** In-memory state for one simulated PSP: its chaos profile, charges and refunds. */
public final class SimulatedPsp {

    public enum ChargeStatus { CAPTURED, DECLINED, REFUNDED }

    public enum DeclineType { HARD, SOFT }

    public record Charge(
            String pspAttemptKey,
            String pspTransactionId,
            ChargeStatus status,
            DeclineType declineType,
            String declineCode,
            long amountMinor,
            String currency,
            String cardBin,
            Instant createdAt) {

        Charge refunded() {
            return new Charge(pspAttemptKey, pspTransactionId, ChargeStatus.REFUNDED, declineType,
                    declineCode, amountMinor, currency, cardBin, createdAt);
        }
    }

    public record Refund(String refundId, String idempotencyKey, String pspAttemptKey, long amountMinor,
                         Instant createdAt) {
    }

    private final String pspId;
    private volatile ChaosProfile profile = ChaosProfile.healthy();
    /** Keyed by the caller's Idempotency-Key (the orchestrator's psp_attempt_key). */
    final ConcurrentHashMap<String, Charge> charges = new ConcurrentHashMap<>();
    /** Keyed by the refund Idempotency-Key. */
    final ConcurrentHashMap<String, Refund> refunds = new ConcurrentHashMap<>();
    final AtomicLong authorizeRequests = new AtomicLong();
    final AtomicLong statusInquiries = new AtomicLong();
    final AtomicLong captures = new AtomicLong();
    final AtomicLong webhooksDelivered = new AtomicLong();
    final AtomicLong webhooksFailed = new AtomicLong();
    final AtomicLong webhooksDuplicated = new AtomicLong();
    final AtomicLong webhooksReordered = new AtomicLong();

    SimulatedPsp(String pspId) {
        this.pspId = pspId;
    }

    public String pspId() {
        return pspId;
    }

    public ChaosProfile profile() {
        return profile;
    }

    void profile(ChaosProfile profile) {
        this.profile = profile;
    }

    void reset() {
        profile = ChaosProfile.healthy();
        charges.clear();
        refunds.clear();
        authorizeRequests.set(0);
        statusInquiries.set(0);
        captures.set(0);
        webhooksDelivered.set(0);
        webhooksFailed.set(0);
        webhooksDuplicated.set(0);
        webhooksReordered.set(0);
    }

    public Stats stats() {
        long declined = charges.values().stream().filter(c -> c.status() == ChargeStatus.DECLINED).count();
        long capturedNow = charges.values().stream().filter(c -> c.status() == ChargeStatus.CAPTURED).count();
        return new Stats(pspId, authorizeRequests.get(), statusInquiries.get(), captures.get(), capturedNow,
                declined, refunds.size(), webhooksDelivered.get(), webhooksFailed.get(), webhooksDuplicated.get(),
                webhooksReordered.get());
    }

    /**
     * @param authorizeRequests every POST /authorize received (including idempotent replays)
     * @param captures          distinct charges that moved money (never double-counted on replay)
     * @param capturedNow       charges currently CAPTURED (captures minus refunded)
     * @param refunds           distinct refunds executed (idempotent replays not counted)
     * @param webhooksDelivered webhook copies answered with 2xx
     */
    public record Stats(String pspId, long authorizeRequests, long statusInquiries, long captures,
                        long capturedNow, long declined, long refunds, long webhooksDelivered, long webhooksFailed,
                        long webhooksDuplicated, long webhooksReordered) {
    }

    public Map<String, Charge> chargesView() {
        return Map.copyOf(charges);
    }
}
