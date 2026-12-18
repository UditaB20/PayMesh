package com.paymesh.routing.bandit;

import java.util.SplittableRandom;
import java.util.random.RandomGenerator;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class BetaSamplerTest {

    @ParameterizedTest(name = "Beta({0}, {1})")
    @CsvSource({"2.0, 1.0", "1.0, 1.0", "0.5, 0.5", "0.3, 4.0", "30.0, 10.0", "250.0, 3.0"})
    void sampleMomentsMatchTheBetaDistribution(double a, double b) {
        RandomGenerator rng = new SplittableRandom(42);
        int n = 200_000;
        double sum = 0;
        double sumSq = 0;
        for (int i = 0; i < n; i++) {
            double x = BetaSampler.sample(a, b, rng);
            assertThat(x).isBetween(0.0, 1.0);
            sum += x;
            sumSq += x * x;
        }
        double mean = sum / n;
        double variance = sumSq / n - mean * mean;
        double expectedMean = a / (a + b);
        double expectedVariance = a * b / ((a + b) * (a + b) * (a + b + 1));
        assertThat(mean).isCloseTo(expectedMean, within(0.02 * expectedMean + 1e-3));
        assertThat(variance).isCloseTo(expectedVariance, within(0.03 * expectedVariance + 1e-4));
    }

    @Test
    void gammaMeanEqualsShape() {
        RandomGenerator rng = new SplittableRandom(7);
        for (double shape : new double[] {0.4, 1.0, 3.5, 20.0}) {
            double sum = 0;
            for (int i = 0; i < 100_000; i++) {
                sum += BetaSampler.gamma(shape, rng);
            }
            assertThat(sum / 100_000).isCloseTo(shape, within(0.02 * shape + 0.01));
        }
    }

    @Test
    void sameSeedGivesTheSameSequence() {
        RandomGenerator r1 = new SplittableRandom(123);
        RandomGenerator r2 = new SplittableRandom(123);
        for (int i = 0; i < 1000; i++) {
            assertThat(BetaSampler.sample(3.0, 2.0, r1)).isEqualTo(BetaSampler.sample(3.0, 2.0, r2));
        }
    }

    @Test
    void rejectsNonPositiveShapes() {
        assertThatThrownBy(() -> BetaSampler.sample(0.0, 1.0, new SplittableRandom(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BetaSampler.sample(1.0, Double.NaN, new SplittableRandom(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
