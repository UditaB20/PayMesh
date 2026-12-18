package com.paymesh.routing;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.random.RandomGenerator;

import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditStore;
import com.paymesh.routing.bandit.BetaSampler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * Textbook Thompson Sampling: one {@code Beta(alpha, beta)} draw per PSP from the un-decayed,
 * non-contextual {@code bandit:vanilla:{psp}} posterior, highest draw wins. No breakers, no exploration
 * floor, no utility: it is the baseline the discounted contextual router is benchmarked against.
 */
@Component
public class VanillaThompsonRouter implements RoutingStrategy {

    private static final Logger log = LoggerFactory.getLogger(VanillaThompsonRouter.class);

    private final BanditStore store;
    private final StaticPriorityRouter fallback;
    private final RandomGenerator rng;

    public VanillaThompsonRouter(BanditStore store, StaticPriorityRouter fallback,
                                 @Qualifier("routingRandom") RandomGenerator rng) {
        this.store = store;
        this.fallback = fallback;
        this.rng = rng;
    }

    @Override
    public RoutingMode mode() {
        return RoutingMode.VANILLA_TS;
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
        PspId best = null;
        double bestDraw = Double.NEGATIVE_INFINITY;
        for (PspId psp : candidates) {
            var posterior = state.get(psp).vanilla().posterior();
            double draw = BetaSampler.sample(posterior.alpha(), posterior.beta(), rng);
            if (draw > bestDraw) {
                bestDraw = draw;
                best = psp;
            }
        }
        return Optional.of(new Selection(best, mode(), SelectionReason.BANDIT));
    }
}
