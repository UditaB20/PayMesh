package com.paymesh.routing.bandit;

/**
 * The bandit's arithmetic as pure functions. {@code bandit-update.lua} implements the same update inside
 * Redis; the Milestone 3 integration tests check the two agree.
 */
public final class BanditMath {

    public static final double INITIAL_ALPHA = 2.0;
    public static final double INITIAL_BETA = 1.0;
    public static final double INITIAL_EMA_LATENCY_MS = 150.0;
    public static final double EMA_WEIGHT = 0.2;

    private BanditMath() {
    }

    /** {@code decayBase ^ max(0, elapsedMs / intervalMs)}. */
    public static double decayFactor(long elapsedMs, long intervalMs, double decayBase) {
        double dt = Math.max(0.0, (double) elapsedMs / intervalMs);
        return Math.pow(decayBase, dt);
    }

    /** One discounted Beta-Bernoulli observation: decay towards the floor of 1.0, then add the reward. */
    public static Posterior observe(Posterior p, double reward, double decay) {
        double alpha = Math.max(1.0, p.alpha() * decay) + reward;
        double beta = Math.max(1.0, p.beta() * decay) + (1.0 - reward);
        return new Posterior(alpha, beta);
    }

    /**
     * Read-time decay: the same discount the next observation would apply, without writing it. Evidence
     * that is not refreshed fades towards the {@code Beta(1,1)} floor, so a PSP that stopped getting
     * traffic (because it was failing) is not judged forever on its last, bad window.
     */
    public static Posterior decayed(Posterior p, long lastUpdatedMs, long nowMs, long intervalMs, double decayBase) {
        if (lastUpdatedMs < 0) {
            return p;
        }
        double d = decayFactor(nowMs - lastUpdatedMs, intervalMs, decayBase);
        return new Posterior(Math.max(1.0, p.alpha() * d), Math.max(1.0, p.beta() * d));
    }

    public static double ema(double previous, double latencyMs) {
        return EMA_WEIGHT * latencyMs + (1.0 - EMA_WEIGHT) * previous;
    }

    /** Contextual evidence: observations beyond the {@code Beta(1,1)} floor. */
    public static double contextualEvidence(Posterior ctx) {
        return Math.max(0.0, (ctx.alpha() - 1.0) + (ctx.beta() - 1.0));
    }

    /** Hierarchical shrinkage: blend the BIN posterior into the PSP-wide one until it has {@code n} observations. */
    public static Posterior shrink(Posterior ctx, Posterior global, double n) {
        double w = Math.min(1.0, contextualEvidence(ctx) / n);
        return new Posterior(w * ctx.alpha() + (1 - w) * global.alpha(), w * ctx.beta() + (1 - w) * global.beta());
    }

    /** {@code U = p - latencyWeight * min(1, ema / cap) - feeWeight * fee}. */
    public static double utility(double pHat, double emaLatencyMs, double feeRate, BanditProperties props) {
        return pHat - props.latencyWeight() * Math.min(1.0, emaLatencyMs / props.latencyCapMs())
                - props.feeWeight() * feeRate;
    }

    public record Posterior(double alpha, double beta) {

        public static final Posterior INITIAL = new Posterior(INITIAL_ALPHA, INITIAL_BETA);

        public double mean() {
            return alpha / (alpha + beta);
        }
    }
}
