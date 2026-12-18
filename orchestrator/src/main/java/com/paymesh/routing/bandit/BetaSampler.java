package com.paymesh.routing.bandit;

import java.util.random.RandomGenerator;

/**
 * Beta(a, b) sampling as {@code X / (X + Y)} with {@code X ~ Gamma(a)}, {@code Y ~ Gamma(b)}, using the
 * Marsaglia-Tsang (2000) squeeze method. Shapes below 1 use the boost
 * {@code Gamma(a) = Gamma(a + 1) * U^(1/a)}. The random source is injected so tests are deterministic.
 */
public final class BetaSampler {

    private BetaSampler() {
    }

    public static double sample(double a, double b, RandomGenerator rng) {
        if (!(a > 0) || !(b > 0)) {
            throw new IllegalArgumentException("Beta shape parameters must be > 0, got " + a + ", " + b);
        }
        double x = gamma(a, rng);
        double y = gamma(b, rng);
        double sum = x + y;
        return sum == 0 ? 0.5 : x / sum;
    }

    static double gamma(double shape, RandomGenerator rng) {
        if (shape < 1.0) {
            double u = rng.nextDouble();
            return gamma(shape + 1.0, rng) * Math.pow(u, 1.0 / shape);
        }
        double d = shape - 1.0 / 3.0;
        double c = 1.0 / Math.sqrt(9.0 * d);
        while (true) {
            double x;
            double v;
            do {
                x = rng.nextGaussian();
                v = 1.0 + c * x;
            } while (v <= 0);
            v = v * v * v;
            double u = rng.nextDouble();
            double x2 = x * x;
            if (u < 1.0 - 0.0331 * x2 * x2) {
                return d * v;
            }
            if (Math.log(u) < 0.5 * x2 + d * (1.0 - v + Math.log(v))) {
                return d * v;
            }
        }
    }
}
