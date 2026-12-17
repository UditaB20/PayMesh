package com.paymesh.reconciliation;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Async reconciliation settings.
 *
 * @param enabled       run the scheduled worker on this node
 * @param initialDelay  delay before the first reconcile poll of an escalated attempt
 * @param pollInterval  delay between worker ticks
 * @param batchSize     attempts claimed per tick (TX-A {@code LIMIT})
 * @param lease         how far TX-A pushes {@code next_reconcile_at}: other workers skip a claimed
 *                      attempt for this long, and a crashed worker's claim expires after it
 * @param backoff       delay after the 1st, 2nd, ... ambiguous inquiry; once exhausted the attempt
 *                      leaves the queue with a RECONCILE_EXHAUSTED alert
 */
@ConfigurationProperties("paymesh.reconcile")
public record ReconcileProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("5s") Duration initialDelay,
        @DefaultValue("2s") Duration pollInterval,
        @DefaultValue("50") int batchSize,
        @DefaultValue("30s") Duration lease,
        @DefaultValue({"5s", "15s", "45s", "120s", "300s"}) List<Duration> backoff) {

    /** Delay after the {@code retries}-th failed inquiry (1-based), or null once retries are exhausted. */
    public Duration backoffAfter(int retries) {
        if (retries < 1 || retries > backoff.size()) {
            return null;
        }
        return backoff.get(retries - 1);
    }
}
