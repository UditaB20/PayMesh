package com.paymesh.routing;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.random.RandomGenerator;

import com.paymesh.psp.PspId;
import com.paymesh.resilience.PspCircuitBreakers;
import com.paymesh.routing.bandit.BanditMath;
import com.paymesh.routing.bandit.BanditMath.Posterior;
import com.paymesh.routing.bandit.BanditProperties;
import com.paymesh.routing.bandit.BanditStore;
import com.paymesh.routing.bandit.BetaSampler;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * Hierarchical discounted contextual Thompson Sampling with a multi-objective utility (ADR 003):
 * <ol>
 *   <li>one Redis round trip reads the contextual and global posteriors of every candidate PSP</li>
 *   <li>OPEN breakers are skipped. A HALF_OPEN PSP that grants a probe permit gets the call ({@code explore}),
 *       so its breaker can close; once its permits are taken it is skipped. If no PSP is eligible, the
 *       lowest-latency candidate is used ({@code fallback})</li>
 *   <li>with probability {@code explorationRate}, a uniformly random eligible PSP ({@code explore})</li>
 *   <li>otherwise both posteriors are decayed to "now" (read-time decay, nothing is written), the BIN posterior is shrunk towards the PSP-wide one by its evidence
 *       ({@code w = min(1, n_ctx / shrinkageN)}), {@code p ~ Beta(alpha_eff, beta_eff)} is sampled, and the
 *       highest {@code U = p - 0.15 min(1, ema / 3000) - 0.05 fee} wins ({@code bandit})</li>
 * </ol>
 */
@Component
public class DiscountedContextualRouter implements RoutingStrategy {

    private static final Logger log = LoggerFactory.getLogger(DiscountedContextualRouter.class);

    private final BanditStore store;
    private final PspCircuitBreakers breakers;
    private final BanditProperties props;
    private final StaticPriorityRouter fallback;
    private final RandomGenerator rng;
    private final Clock clock;

    public DiscountedContextualRouter(BanditStore store, PspCircuitBreakers breakers, BanditProperties props,
                                      StaticPriorityRouter fallback, @Qualifier("routingRandom") RandomGenerator rng,
                                      Clock clock) {
        this.clock = clock;
        this.store = store;
        this.breakers = breakers;
        this.props = props;
        this.fallback = fallback;
        this.rng = rng;
    }

    @Override
    public RoutingMode mode() {
        return RoutingMode.DISCOUNTED_CTX_TS;
    }

    @Override
    public Optional<Selection> select(RoutingContext context, Set<PspId> excluded) {
        List<PspId> candidates = Arrays.stream(PspId.values()).filter(p -> !excluded.contains(p)).toList();
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        Map<PspId, BanditStore.PspState> state;
        try {
            state = store.read(context.cardBin(), context.currency(), candidates);
        } catch (RuntimeException e) {
            log.warn("bandit state unavailable, routing in static order: {}", e.toString());
            return fallback.firstAllowed(excluded).map(p -> new Selection(p, mode(), SelectionReason.FALLBACK));
        }

        // 2. Breaker filter.
        List<PspId> eligible = new ArrayList<>();
        Set<PspId> permits = EnumSet.noneOf(PspId.class);
        for (PspId psp : candidates) {
            CircuitBreaker breaker = breakers.breaker(psp);
            switch (breaker.getState()) {
                case OPEN, FORCED_OPEN -> { }
                case HALF_OPEN -> {
                    if (breaker.tryAcquirePermission()) {
                        eligible.add(psp);
                        permits.add(psp);
                    }
                }
                default -> eligible.add(psp);
            }
        }
        if (eligible.isEmpty()) {
            PspId fastest = candidates.stream()
                    .min(Comparator.comparingDouble(p -> state.get(p).global().emaLatencyMs())).orElseThrow();
            return Optional.of(new Selection(fastest, mode(), SelectionReason.FALLBACK));
        }

        // 3. Exploration: a HALF_OPEN PSP that granted a probe permit gets the probe (its posterior still carries
        //    the failures that opened the breaker, so the bandit alone would starve it); otherwise the 3% floor.
        PspId chosen;
        SelectionReason reason;
        if (!permits.isEmpty()) {
            chosen = permits.iterator().next();
            reason = SelectionReason.EXPLORE;
        } else if (rng.nextDouble() < props.explorationRate()) {
            chosen = eligible.get(rng.nextInt(eligible.size()));
            reason = SelectionReason.EXPLORE;
        } else {
            chosen = bestUtility(eligible, state);
            reason = SelectionReason.BANDIT;
        }
        for (PspId p : permits) {
            if (p != chosen) {
                breakers.release(p);
            }
        }
        return Optional.of(new Selection(chosen, mode(), reason, permits.contains(chosen)));
    }

    private PspId bestUtility(List<PspId> eligible, Map<PspId, BanditStore.PspState> state) {
        PspId best = null;
        double bestU = Double.NEGATIVE_INFINITY;
        for (PspId psp : eligible) {
            BanditStore.PspState s = state.get(psp);
            long now = clock.millis();
            long interval = props.decayInterval().toMillis();
            Posterior ctx = BanditMath.decayed(s.ctx().posterior(), s.ctx().lastUpdatedMs(), now, interval, props.decayBase());
            Posterior global = BanditMath.decayed(s.global().posterior(), s.global().lastUpdatedMs(), now, interval,
                    props.decayBase());
            double w = Math.min(1.0, BanditMath.contextualEvidence(ctx) / props.shrinkageN());
            Posterior eff = BanditMath.shrink(ctx, global, props.shrinkageN());
            double ema = w * s.ctx().emaLatencyMs() + (1 - w) * s.global().emaLatencyMs();
            double pHat = BetaSampler.sample(eff.alpha(), eff.beta(), rng);
            double u = BanditMath.utility(pHat, ema, props.feeRate(psp), props);
            if (u > bestU) {
                bestU = u;
                best = psp;
            }
        }
        return best;
    }
}
