package com.paymesh.routing;

import java.time.Clock;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.resilience.CircuitBreakerProperties;
import com.paymesh.resilience.PspCircuitBreakers;
import com.paymesh.routing.bandit.BanditMath.Posterior;
import com.paymesh.routing.bandit.BanditMathTest;
import com.paymesh.routing.bandit.BanditProperties;
import com.paymesh.routing.bandit.BanditStore;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DiscountedContextualRouterTest {

    static final BanditProperties PROPS = BanditMathTest.PROPS;
    static final RoutingContext CTX = new RoutingContext("411111", "INR", 1000);

    FakeStore store;
    PspCircuitBreakers breakers;

    @BeforeEach
    void setUp() {
        store = new FakeStore();
        breakers = new PspCircuitBreakers(new CircuitBreakerProperties(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED,
                10, 5, 50, java.time.Duration.ofMillis(1500), 80, java.time.Duration.ofMinutes(5), 2), store,
                new SimpleMeterRegistry());
    }

    DiscountedContextualRouter router(long seed, BanditProperties props) {
        return new DiscountedContextualRouter(store, breakers, props, new StaticPriorityRouter(List.of(PspId.values())),
                new SplittableRandom(seed), Clock.systemUTC());
    }

    Map<PspId, Integer> picks(DiscountedContextualRouter router, int n, Set<PspId> excluded) {
        Map<PspId, Integer> out = new EnumMap<>(PspId.class);
        for (int i = 0; i < n; i++) {
            out.merge(router.select(CTX, excluded).orElseThrow().psp(), 1, Integer::sum);
        }
        return out;
    }

    @Test
    void contextualEvidenceOverridesAHealthyGlobalPosterior() {
        // PSP_A is great overall but failing for this BIN; PSP_B is fine everywhere.
        store.set(PspId.PSP_A, new Posterior(3, 40), new Posterior(200, 5), 40);
        store.set(PspId.PSP_B, new Posterior(30, 2), new Posterior(150, 8), 40);
        store.set(PspId.PSP_C, new Posterior(1, 1), new Posterior(20, 20), 40);
        Map<PspId, Integer> picks = picks(router(1, PROPS), 2000, Set.of());
        assertThat(picks.getOrDefault(PspId.PSP_B, 0)).isGreaterThan(1850);
    }

    @Test
    void withoutContextualEvidenceTheGlobalPosteriorDecides() {
        store.set(PspId.PSP_A, new Posterior(1, 1), new Posterior(300, 3), 40);
        store.set(PspId.PSP_B, new Posterior(1, 1), new Posterior(30, 30), 40);
        store.set(PspId.PSP_C, new Posterior(1, 1), new Posterior(30, 30), 40);
        assertThat(picks(router(2, PROPS), 2000, Set.of()).getOrDefault(PspId.PSP_A, 0)).isGreaterThan(1900);
    }

    @Test
    void explorationFloorPicksEveryEligiblePspAtRoughlyTheConfiguredRate() {
        store.set(PspId.PSP_A, new Posterior(500, 1), new Posterior(500, 1), 40);
        store.set(PspId.PSP_B, new Posterior(1, 500), new Posterior(1, 500), 40);
        store.set(PspId.PSP_C, new Posterior(1, 500), new Posterior(1, 500), 40);
        DiscountedContextualRouter router = router(3, PROPS);
        int explored = 0;
        int n = 20_000;
        for (int i = 0; i < n; i++) {
            if (router.select(CTX, Set.of()).orElseThrow().reason() == SelectionReason.EXPLORE) {
                explored++;
            }
        }
        assertThat(explored / (double) n).isBetween(0.025, 0.035);
        Map<PspId, Integer> picks = picks(router, n, Set.of());
        // B and C only ever win through exploration: ~1% each.
        assertThat(picks.getOrDefault(PspId.PSP_B, 0) / (double) n).isBetween(0.005, 0.015);
        assertThat(picks.getOrDefault(PspId.PSP_C, 0) / (double) n).isBetween(0.005, 0.015);
    }

    @Test
    void openBreakersAreSkippedAndExcludedPspsNeverReturned() {
        store.set(PspId.PSP_A, new Posterior(500, 1), new Posterior(500, 1), 40);
        store.set(PspId.PSP_B, new Posterior(50, 10), new Posterior(50, 10), 40);
        store.set(PspId.PSP_C, new Posterior(40, 10), new Posterior(40, 10), 40);
        breakers.breaker(PspId.PSP_A).transitionToOpenState();
        Map<PspId, Integer> picks = picks(router(4, PROPS), 2000, Set.of());
        assertThat(picks).doesNotContainKey(PspId.PSP_A);
        Map<PspId, Integer> failover = picks(router(5, PROPS), 500, EnumSet.of(PspId.PSP_B));
        assertThat(failover.keySet()).containsOnly(PspId.PSP_C);
    }

    @Test
    void allOpenFallsBackToTheLowestLatencyCandidate() {
        store.set(PspId.PSP_A, new Posterior(500, 1), new Posterior(500, 1), 900);
        store.set(PspId.PSP_B, new Posterior(5, 50), new Posterior(5, 50), 35);
        store.set(PspId.PSP_C, new Posterior(5, 5), new Posterior(5, 5), 400);
        for (PspId p : PspId.values()) {
            breakers.breaker(p).transitionToOpenState();
        }
        Selection s = router(6, PROPS).select(CTX, Set.of()).orElseThrow();
        assertThat(s.psp()).isEqualTo(PspId.PSP_B);
        assertThat(s.reason()).isEqualTo(SelectionReason.FALLBACK);
    }

    @Test
    void halfOpenPspGetsOnlyItsProbePermits() {
        store.set(PspId.PSP_A, new Posterior(2, 40), new Posterior(2, 40), 40); // still remembers its outage
        store.set(PspId.PSP_B, new Posterior(50, 10), new Posterior(50, 10), 40);
        store.set(PspId.PSP_C, new Posterior(50, 10), new Posterior(50, 10), 40);
        CircuitBreaker a = breakers.breaker(PspId.PSP_A);
        a.transitionToOpenState();
        a.transitionToHalfOpenState();
        DiscountedContextualRouter router = router(7, noExploration());
        List<Selection> picks = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> router.select(CTX, Set.of()).orElseThrow()).toList();
        // PSP_A's posterior is irrelevant here: the 2 configured probes go to it first, then it is skipped.
        assertThat(picks.subList(0, 2)).allMatch(s -> s.psp() == PspId.PSP_A && s.holdsPermit()
                && s.reason() == SelectionReason.EXPLORE);
        assertThat(picks.subList(2, 10)).noneMatch(s -> s.psp() == PspId.PSP_A);
        // Two successful probes close it again.
        breakers.record(PspId.PSP_A, OutcomeCategory.SUCCEEDED, 20, true);
        breakers.record(PspId.PSP_A, OutcomeCategory.SUCCEEDED, 20, true);
        assertThat(a.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void staleFailuresFadeSoARecoveredPspIsTriedAgain() {
        // PSP_A's BIN posterior was last written (badly) 2 minutes ago; its PSP-wide posterior is fresh and healthy.
        long now = System.currentTimeMillis();
        store.state.put(PspId.PSP_A, new BanditStore.PspState(
                new BanditStore.Stats(new Posterior(3, 30), 40, now - 120_000),
                new BanditStore.Stats(new Posterior(200, 4), 40, now),
                new BanditStore.Stats(new Posterior(200, 4), 40, now)));
        store.set(PspId.PSP_B, new Posterior(60, 4), new Posterior(60, 4), 40);
        store.set(PspId.PSP_C, new Posterior(60, 4), new Posterior(60, 4), 40);
        // 12 decay intervals: 0.9^12 = 0.28 -> ctx ~ Beta(1, 8.5), n = 7.5, w = 0.38: still mostly global.
        Map<PspId, Integer> picks = picks(router(8, PROPS), 2000, Set.of());
        assertThat(picks.getOrDefault(PspId.PSP_A, 0)).isGreaterThan(1000);
    }

    @Test
    void hardDeclinesNeverTouchTheBreaker() {
        CircuitBreaker a = breakers.breaker(PspId.PSP_A);
        for (int i = 0; i < 50; i++) {
            breakers.record(PspId.PSP_A, OutcomeCategory.HARD_DECLINE, 30, false);
        }
        assertThat(a.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(a.getMetrics().getNumberOfBufferedCalls()).isZero();
        for (int i = 0; i < 10; i++) {
            breakers.record(PspId.PSP_A, OutcomeCategory.RETRYABLE_FAILURE, 30, false);
        }
        assertThat(a.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void slowSuccessesCountTowardsTheSlowCallRate() {
        CircuitBreaker a = breakers.breaker(PspId.PSP_A);
        for (int i = 0; i < 10; i++) {
            breakers.record(PspId.PSP_A, OutcomeCategory.SUCCEEDED, 1900, false);
        }
        assertThat(a.getMetrics().getNumberOfSlowSuccessfulCalls()).isEqualTo(10);
        assertThat(a.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    static BanditProperties noExploration() {
        BanditProperties p = PROPS;
        return new BanditProperties(p.enabled(), p.groupId(), p.decayBase(), p.decayInterval(), p.shrinkageN(), 0.0,
                p.latencyWeight(), p.latencyCapMs(), p.feeWeight(), p.feeRates(), p.metricCardBins(), p.dedupTtl(),
                p.softenFactor());
    }

    /** In-memory stand-in for the Redis store. */
    static final class FakeStore extends BanditStore {
        final Map<PspId, PspState> state = new EnumMap<>(PspId.class);

        FakeStore() {
            super(null, PROPS, Clock.systemUTC());
        }

        void set(PspId psp, Posterior ctx, Posterior global, double emaLatencyMs) {
            long now = System.currentTimeMillis();
            state.put(psp, new PspState(new Stats(ctx, emaLatencyMs, now), new Stats(global, emaLatencyMs, now),
                    new Stats(global, emaLatencyMs, now)));
        }

        @Override
        public Map<PspId, PspState> read(String cardBin, String currency, Collection<PspId> psps) {
            Map<PspId, PspState> out = new LinkedHashMap<>();
            psps.forEach(p -> out.put(p, state.get(p)));
            return out;
        }

        @Override
        public long soften(PspId psp) {
            return 0;
        }
    }
}
