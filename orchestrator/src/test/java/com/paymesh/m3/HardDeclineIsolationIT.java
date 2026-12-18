package com.paymesh.m3;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.IntStream;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditMath;
import com.paymesh.routing.bandit.BanditMath.Posterior;
import com.paymesh.routing.bandit.BanditStore;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class HardDeclineIsolationIT extends M3IntegrationSupport {

    @Test
    @DisplayName("Gate M3-1: a burst of PSP_A hard declines leaves Redis alpha/beta/ema untouched and the breaker CLOSED with 0 failures")
    void hardDeclinesNeitherTeachTheBanditNorTripTheBreaker() throws Exception {
        setStrategy("STATIC"); // every first attempt goes to PSP_A
        double before = banditUpdatesTotal();
        List<UUID> warm = parallel(4, calls(12, "411111"));
        awaitBanditQuiet(before + attemptCount(warm));
        assertThat(warm).allSatisfy(id -> assertThat(paymentStatus(id)).isEqualTo("SUCCEEDED"));

        List<String> keys = List.of(BanditStore.ctxKey("411111", "INR", PspId.PSP_A), BanditStore.globalKey(PspId.PSP_A),
                BanditStore.vanillaKey(PspId.PSP_A));
        Map<String, Map<Object, Object>> snapshot = new java.util.LinkedHashMap<>();
        keys.forEach(k -> snapshot.put(k, hash(k)));
        assertThat(snapshot.values()).allSatisfy(h -> assertThat(h).containsKeys("alpha", "beta", "ema_latency_ms"));
        CircuitBreaker a = breakers.breaker(PspId.PSP_A);
        int bufferedBefore = a.getMetrics().getNumberOfBufferedCalls();

        chaos("PSP_A", Map.of("hardDeclineRate", 1.0));
        double ignoredBefore = banditUpdates("IGNORED");
        List<UUID> declined = parallel(8, calls(100, "411111"));
        assertThat(declined).allSatisfy(id -> {
            assertThat(paymentStatus(id)).isEqualTo("DECLINED");
            assertThat(attempts(id)).hasSize(1); // a hard decline never fails over
        });
        awaitBanditQuiet(before + attemptCount(warm) + attemptCount(declined));

        assertThat(banditUpdates("IGNORED") - ignoredBefore).isEqualTo(100);
        keys.forEach(k -> assertThat(hash(k)).as(k).isEqualTo(snapshot.get(k)));
        assertThat(a.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(a.getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(a.getMetrics().getNumberOfSlowCalls()).isZero();
        assertThat(a.getMetrics().getNumberOfBufferedCalls()).isEqualTo(bufferedBefore);
        System.out.printf("Gate M3-1: 100 hard declines -> %d ignored by the bandit, PSP_A breaker %s with %d failed calls%n",
                (long) (banditUpdates("IGNORED") - ignoredBefore), a.getState(), a.getMetrics().getNumberOfFailedCalls());
    }

    @Test
    @DisplayName("Gate M3-1: bandit-update.lua matches BanditMath exactly, and a redelivered attempt is counted once")
    void luaMatchesTheReferenceMathAndDedupsByAttemptId() {
        long t0 = 1_800_000_000_000L;
        String bin = "999001";
        Posterior expected = Posterior.INITIAL;
        double ema = BanditMath.INITIAL_EMA_LATENCY_MS;
        long last = t0;
        Object[][] events = {
                {OutcomeCategory.SUCCEEDED, 40L, 0L},
                {OutcomeCategory.SUCCEEDED, 60L, 2_500L},
                {OutcomeCategory.RETRYABLE_FAILURE, 1900L, 13_000L},
                {OutcomeCategory.AMBIGUOUS_TIMEOUT, 2000L, 47_000L},
                {OutcomeCategory.SUCCEEDED, 30L, 47_000L}};
        for (Object[] e : events) {
            OutcomeCategory outcome = (OutcomeCategory) e[0];
            long latency = (long) e[1];
            long now = t0 + (long) e[2];
            assertThat(bandit.record(UUID.randomUUID().toString(), PspId.PSP_C, bin, "INR", outcome, latency, now))
                    .isEqualTo(BanditStore.UpdateResult.UPDATED);
            // The IT profile's decay unit is 3s (production: 10s); same formula.
            double decay = BanditMath.decayFactor(now - last, 3_000, 0.90);
            expected = BanditMath.observe(expected, outcome == OutcomeCategory.SUCCEEDED ? 1 : 0, decay);
            ema = BanditMath.ema(ema, latency);
            last = now;
        }
        Map<Object, Object> ctx = hash(BanditStore.ctxKey(bin, "INR", PspId.PSP_C));
        assertThat(Double.parseDouble(ctx.get("alpha").toString())).isCloseTo(expected.alpha(), within(1e-9));
        assertThat(Double.parseDouble(ctx.get("beta").toString())).isCloseTo(expected.beta(), within(1e-9));
        assertThat(Double.parseDouble(ctx.get("ema_latency_ms").toString())).isCloseTo(ema, within(1e-9));

        String attempt = UUID.randomUUID().toString();
        assertThat(bandit.record(attempt, PspId.PSP_C, bin, "INR", OutcomeCategory.SUCCEEDED, 10, t0 + 60_000))
                .isEqualTo(BanditStore.UpdateResult.UPDATED);
        Map<Object, Object> afterFirst = hash(BanditStore.ctxKey(bin, "INR", PspId.PSP_C));
        assertThat(bandit.record(attempt, PspId.PSP_C, bin, "INR", OutcomeCategory.SUCCEEDED, 10, t0 + 61_000))
                .isEqualTo(BanditStore.UpdateResult.DUPLICATE);
        assertThat(hash(BanditStore.ctxKey(bin, "INR", PspId.PSP_C))).isEqualTo(afterFirst);
        assertThat(redis.opsForSet().isMember(BanditStore.binsKey(PspId.PSP_C), bin + ":INR")).isTrue();
    }

    private List<Callable<UUID>> calls(int n, String bin) {
        return IntStream.range(0, n).<Callable<UUID>>mapToObj(i -> () -> pay(bin)).toList();
    }
}
