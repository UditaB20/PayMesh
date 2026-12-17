package com.paymesh.simulator;

import java.util.Map;

/**
 * Live fault profile for one simulated PSP. Rates are probabilities in {@code [0, 1]} and are
 * evaluated in this order for each new authorization: {@code requestLossRate},
 * {@code timeoutDropRate}, {@code unavailableRate}, {@code hardDeclineRate},
 * {@code softDeclineRate}; anything left over is captured.
 *
 * @param baseLatencyMs            latency added to every authorize call
 * @param p99LatencyMs             latency used instead of the base latency for ~1% of calls
 * @param softDeclineRate          issuer soft decline (HTTP 402, declineType=SOFT): retryable
 * @param hardDeclineRate          issuer hard decline (HTTP 402, declineType=HARD): terminal
 * @param timeoutDropRate          the charge IS captured and persisted, then the response is
 *                                 delayed by {@code dropDelayMs} so the caller times out
 *                                 (real ambiguity: money moved, caller doesn't know)
 * @param requestLossRate          the request is "lost" before the PSP processes it: nothing is
 *                                 persisted, and the caller times out (status inquiry = NOT_FOUND)
 * @param unavailableRate          HTTP 503 without processing (retryable)
 * @param statusInquiryFailureRate status inquiries stall for {@code inquiryStallMs} then 504
 * @param duplicateWebhookRate     probability that each webhook is delivered twice (same providerEventId)
 * @param outOfOrderWebhookRate    probability that a charge's webhooks are delivered in reverse order
 *                                 (e.g. CAPTURED before AUTHORIZED)
 * @param dropDelayMs              how long a dropped/lost response is held (default 5000)
 * @param inquiryStallMs           how long a failing status inquiry stalls (default 3000)
 * @param binOverrides             per-card-BIN overrides of latency and decline rates
 * @param statusInquiryStatusOverride if set, every status inquiry answers HTTP 200 with this status
 *                                 (e.g. PENDING, PROCESSING, FAILED) instead of the stored truth
 * @param statusInquiryHttpStatus  if set, every status inquiry answers with this HTTP error code (e.g. 503)
 * @param webhookUrl               where this PSP POSTs signed webhooks; null = the simulator's default
 *                                 ({@code psp.webhook-base-url}/{pspId}), or no webhooks if that is unset too
 * @param webhookDelayMs           delay between the event and its webhook delivery
 * @param ghostCaptureRate         the request looks lost (504 after {@code dropDelayMs}, inquiry says
 *                                 NOT_FOUND), but the PSP captures it {@code webhookDelayMs} later and sends
 *                                 a CAPTURED webhook: the split-brain scenario
 * @param postProcessingLatencyMs  latency added AFTER the charge is persisted and its webhooks are queued,
 *                                 so webhooks can overtake the synchronous response
 * @param inquiryLatencyMs         latency added to every status inquiry
 */
public record ChaosProfile(
        Long baseLatencyMs,
        Long p99LatencyMs,
        Double softDeclineRate,
        Double hardDeclineRate,
        Double timeoutDropRate,
        Double requestLossRate,
        Double unavailableRate,
        Double statusInquiryFailureRate,
        Double duplicateWebhookRate,
        Double outOfOrderWebhookRate,
        Long dropDelayMs,
        Long inquiryStallMs,
        Map<String, BinOverride> binOverrides,
        String statusInquiryStatusOverride,
        Integer statusInquiryHttpStatus,
        String webhookUrl,
        Long webhookDelayMs,
        Double ghostCaptureRate,
        Long postProcessingLatencyMs,
        Long inquiryLatencyMs) {

    public static final long DEFAULT_DROP_DELAY_MS = 5_000;
    public static final long DEFAULT_INQUIRY_STALL_MS = 3_000;

    /** Fields omitted from a PUT /chaos body default to 0 (no fault), so profiles can be partial. */
    public ChaosProfile {
        baseLatencyMs = orZero(baseLatencyMs);
        p99LatencyMs = p99LatencyMs == null ? baseLatencyMs : p99LatencyMs;
        softDeclineRate = orZero(softDeclineRate);
        hardDeclineRate = orZero(hardDeclineRate);
        timeoutDropRate = orZero(timeoutDropRate);
        requestLossRate = orZero(requestLossRate);
        unavailableRate = orZero(unavailableRate);
        statusInquiryFailureRate = orZero(statusInquiryFailureRate);
        duplicateWebhookRate = orZero(duplicateWebhookRate);
        outOfOrderWebhookRate = orZero(outOfOrderWebhookRate);
        dropDelayMs = dropDelayMs != null && dropDelayMs > 0 ? dropDelayMs : DEFAULT_DROP_DELAY_MS;
        inquiryStallMs = inquiryStallMs != null && inquiryStallMs > 0 ? inquiryStallMs : DEFAULT_INQUIRY_STALL_MS;
        binOverrides = binOverrides == null ? Map.of() : Map.copyOf(binOverrides);
        webhookUrl = webhookUrl == null || webhookUrl.isBlank() ? null : webhookUrl;
        webhookDelayMs = orZero(webhookDelayMs);
        ghostCaptureRate = orZero(ghostCaptureRate);
        postProcessingLatencyMs = orZero(postProcessingLatencyMs);
        inquiryLatencyMs = orZero(inquiryLatencyMs);
    }

    /** Healthy PSP: 20ms latency, every authorization captured. */
    public static ChaosProfile healthy() {
        return new ChaosProfile(20L, 20L, null, null, null, null, null, null, null, null, null, null, Map.of(),
                null, null, null, null, null, null, null);
    }

    private static long orZero(Long v) {
        return v == null ? 0 : v;
    }

    private static double orZero(Double v) {
        return v == null ? 0 : v;
    }

    /** Applies the override for {@code cardBin}, if any. */
    public ChaosProfile forBin(String cardBin) {
        BinOverride o = cardBin == null ? null : binOverrides.get(cardBin);
        if (o == null) {
            return this;
        }
        return new ChaosProfile(
                o.baseLatencyMs() != null ? o.baseLatencyMs() : baseLatencyMs,
                o.p99LatencyMs() != null ? o.p99LatencyMs() : p99LatencyMs,
                o.softDeclineRate() != null ? o.softDeclineRate() : softDeclineRate,
                o.hardDeclineRate() != null ? o.hardDeclineRate() : hardDeclineRate,
                o.timeoutDropRate() != null ? o.timeoutDropRate() : timeoutDropRate,
                requestLossRate,
                unavailableRate,
                statusInquiryFailureRate,
                duplicateWebhookRate,
                outOfOrderWebhookRate,
                dropDelayMs,
                inquiryStallMs,
                Map.of(),
                statusInquiryStatusOverride,
                statusInquiryHttpStatus,
                webhookUrl,
                webhookDelayMs,
                ghostCaptureRate,
                postProcessingLatencyMs,
                inquiryLatencyMs);
    }

    /** Per-BIN override; {@code null} fields inherit from the PSP-wide profile. */
    public record BinOverride(
            Long baseLatencyMs,
            Long p99LatencyMs,
            Double softDeclineRate,
            Double hardDeclineRate,
            Double timeoutDropRate) {
    }
}
