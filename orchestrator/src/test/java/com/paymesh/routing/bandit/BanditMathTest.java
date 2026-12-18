package com.paymesh.routing.bandit;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditMath.Posterior;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

public class BanditMathTest {

    public static final BanditProperties PROPS = new BanditProperties(true, "g", 0.90, Duration.ofSeconds(10), 20, 0.03,
            0.15, 3000, 0.05, Map.of(PspId.PSP_A, 0.018, PspId.PSP_B, 0.020, PspId.PSP_C, 0.022),
            List.of("411111", "424242"), Duration.ofHours(24), 0.5);

    @Test
    void decayIsOneWithNoElapsedTimeAndNeverAmplifies() {
        assertThat(BanditMath.decayFactor(0, 10_000, 0.9)).isEqualTo(1.0);
        assertThat(BanditMath.decayFactor(-5_000, 10_000, 0.9)).isEqualTo(1.0); // clock skew: no growth
        assertThat(BanditMath.decayFactor(10_000, 10_000, 0.9)).isCloseTo(0.9, within(1e-12));
        assertThat(BanditMath.decayFactor(25_000, 10_000, 0.9)).isCloseTo(Math.pow(0.9, 2.5), within(1e-12));
    }

    @Test
    void halfLifeIsAboutSixtyFiveSeconds() {
        assertThat(BanditMath.decayFactor(65_000, 10_000, 0.9)).isCloseTo(0.5, within(0.01));
    }

    @Test
    void observationDecaysTowardsTheFloorThenAddsTheReward() {
        Posterior p = new Posterior(50, 3);
        Posterior success = BanditMath.observe(p, 1, 0.5);
        assertThat(success.alpha()).isCloseTo(26.0, within(1e-12));
        assertThat(success.beta()).isCloseTo(1.5, within(1e-12));

        Posterior failure = BanditMath.observe(p, 0, 0.1);
        assertThat(failure.alpha()).isCloseTo(5.0, within(1e-12));
        assertThat(failure.beta()).isCloseTo(2.0, within(1e-12)); // max(1, 0.3) + 1

        Posterior old = BanditMath.observe(new Posterior(1.2, 1.1), 1, 0.01);
        assertThat(old.alpha()).isEqualTo(2.0);
        assertThat(old.beta()).isEqualTo(1.0);
    }

    @Test
    void readTimeDecayFadesStaleEvidenceWithoutGoingBelowTheFloor() {
        Posterior bad = new Posterior(3, 40);
        assertThat(BanditMath.decayed(bad, -1, 1_000_000, 10_000, 0.9)).isEqualTo(bad); // never written
        assertThat(BanditMath.decayed(bad, 1_000_000, 1_000_000, 10_000, 0.9)).isEqualTo(bad);
        Posterior faded = BanditMath.decayed(bad, 0, 120_000, 10_000, 0.9); // 12 intervals: x0.282
        assertThat(faded.alpha()).isEqualTo(1.0);
        assertThat(faded.beta()).isCloseTo(40 * Math.pow(0.9, 12), within(1e-9));
        assertThat(BanditMath.contextualEvidence(faded)).isLessThan(BanditMath.contextualEvidence(bad) / 3);
    }

    @Test
    void emaWeightsTheNewSampleAtTwentyPercent() {
        assertThat(BanditMath.ema(150, 1900)).isCloseTo(500.0, within(1e-12));
        assertThat(BanditMath.ema(500, 500)).isCloseTo(500.0, within(1e-12));
    }

    @Test
    void shrinkageMovesFromGlobalToContextWithEvidence() {
        Posterior global = new Posterior(90, 10);
        Posterior noEvidence = new Posterior(1, 1);
        assertThat(BanditMath.shrink(noEvidence, global, 20)).isEqualTo(global);

        Posterior tenObs = new Posterior(3, 9); // n = 2 + 8 = 10 -> w = 0.5
        Posterior half = BanditMath.shrink(tenObs, global, 20);
        assertThat(half.alpha()).isCloseTo(46.5, within(1e-12));
        assertThat(half.beta()).isCloseTo(9.5, within(1e-12));

        Posterior rich = new Posterior(5, 40); // n = 43 -> w = 1
        assertThat(BanditMath.shrink(rich, global, 20)).isEqualTo(rich);
    }

    @Test
    void utilityPenalisesLatencyUpToTheCapAndFees() {
        assertThat(BanditMath.utility(0.9, 0, 0.0, PROPS)).isCloseTo(0.9, within(1e-12));
        assertThat(BanditMath.utility(0.9, 1500, 0.018, PROPS)).isCloseTo(0.9 - 0.075 - 0.0009, within(1e-12));
        assertThat(BanditMath.utility(0.9, 9000, 0.0, PROPS)).isCloseTo(0.75, within(1e-12)); // capped at 3000ms
    }

    @Test
    void cheaperPspWinsOnEqualSuccessAndLatency() {
        double a = BanditMath.utility(0.95, 100, PROPS.feeRate(PspId.PSP_A), PROPS);
        double c = BanditMath.utility(0.95, 100, PROPS.feeRate(PspId.PSP_C), PROPS);
        assertThat(a).isGreaterThan(c);
    }

    @Test
    void fastSlightlyWorsePspCanBeatASlowOne() {
        // 1900ms brownout latency costs 0.095 of utility: a 2-point success edge does not make up for it.
        double slow = BanditMath.utility(0.97, 1900, 0.018, PROPS);
        double fast = BanditMath.utility(0.95, 30, 0.020, PROPS);
        assertThat(fast).isGreaterThan(slow);
    }

    @Test
    void binLabelsAreWhitelisted() {
        assertThat(PROPS.binLabel("411111")).isEqualTo("411111");
        assertThat(PROPS.binLabel("400000")).isEqualTo("other");
        assertThat(PROPS.binLabel(null)).isEqualTo("other");
    }
}
