package com.paymesh.routing.bandit;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.paymesh.psp.PspId;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Hierarchical discounted Thompson Sampling settings (ADR 003).
 *
 * @param enabled             consume {@code payment.attempt.telemetry} into Redis on this node
 * @param groupId             Kafka consumer group of the bandit telemetry consumer
 * @param decayBase           per-interval decay factor of the contextual and global posteriors (0.90)
 * @param decayInterval       time unit of the decay exponent: {@code decay = decayBase ^ (dt / decayInterval)}
 * @param shrinkageN          contextual evidence at which the BIN posterior gets full weight (20)
 * @param explorationRate     probability of a uniformly random eligible PSP (0.03)
 * @param latencyWeight       utility penalty weight of the latency term (0.15)
 * @param latencyCapMs        latency at which the latency penalty saturates (3000)
 * @param feeWeight           utility penalty weight of the fee rate (0.05)
 * @param feeRates            fee rate per PSP
 * @param metricCardBins      card BINs kept as metric label values; any other BIN is reported as {@code other}
 * @param dedupTtl            how long an attempt id is remembered, so redeliveries are not counted twice
 * @param softenFactor        beta multiplier applied by the breaker recovery hook (0.5)
 */
@ConfigurationProperties("paymesh.bandit")
public record BanditProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("paymesh-bandit") String groupId,
        @DefaultValue("0.90") double decayBase,
        @DefaultValue("10s") Duration decayInterval,
        @DefaultValue("20") double shrinkageN,
        @DefaultValue("0.03") double explorationRate,
        @DefaultValue("0.15") double latencyWeight,
        @DefaultValue("3000") double latencyCapMs,
        @DefaultValue("0.05") double feeWeight,
        @DefaultValue({"PSP_A=0.018", "PSP_B=0.020", "PSP_C=0.022"}) Map<PspId, Double> feeRates,
        @DefaultValue({"411111", "424242", "555555"}) List<String> metricCardBins,
        @DefaultValue("24h") Duration dedupTtl,
        @DefaultValue("0.5") double softenFactor) {

    public double feeRate(PspId psp) {
        return feeRates.getOrDefault(psp, 0.0);
    }

    /** Low-cardinality label value for a card BIN. */
    public String binLabel(String cardBin) {
        return cardBin != null && metricCardBins.contains(cardBin) ? cardBin : "other";
    }
}
