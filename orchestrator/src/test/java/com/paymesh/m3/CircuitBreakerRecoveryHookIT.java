package com.paymesh.m3;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.IntStream;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditStore;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

class CircuitBreakerRecoveryHookIT extends M3IntegrationSupport {

    @Test
    @DisplayName("Gate M3-3: OPEN breaker is skipped, HALF_OPEN probes close it, and the recovery hook softens Redis beta")
    void breakerOpensIsSkippedRecoversAndSoftensTheBandit() throws Exception {
        CircuitBreaker a = breakers.breaker(PspId.PSP_A);
        // PSP_A starts as the clear favourite for both BINs (and is the cheapest).
        seed(PspId.PSP_A, 150, 2);
        seed(PspId.PSP_B, 40, 4);
        seed(PspId.PSP_C, 40, 4);

        // 1. Sustained retryable failures on PSP_A (HTTP 503): payments still succeed via failover.
        chaos("PSP_A", Map.of("unavailableRate", 1.0));
        double before = banditUpdatesTotal();
        List<UUID> tripping = new java.util.ArrayList<>();
        while (a.getState() != CircuitBreaker.State.OPEN && tripping.size() < 60) {
            UUID id = pay(tripping.size() % 2 == 0 ? "411111" : "424242");
            assertThat(paymentStatus(id)).isEqualTo("SUCCEEDED");
            tripping.add(id);
        }
        int sent = tripping.size();
        assertThat(a.getState()).as("PSP_A breaker after %d payments", sent).isEqualTo(CircuitBreaker.State.OPEN);

        // 2. While OPEN, the router never picks PSP_A, even though its bandit history still favours it.
        List<UUID> whileOpen = parallel(8, calls(16));
        assertThat(a.getState()).isEqualTo(CircuitBreaker.State.OPEN); // all sent within the 2s open window
        assertThat(whileOpen).allSatisfy(id -> assertThat(firstPsp(id)).isNotEqualTo("PSP_A"));

        // Let telemetry settle (all of it, not only a count that other traffic could satisfy), then remember
        // PSP_A's beta.
        awaitBanditQuiet(before + attemptCount(tripping) + attemptCount(whileOpen));
        double globalBeta = beta(BanditStore.globalKey(PspId.PSP_A));
        double softenedBefore = counterSum("paymesh_bandit_soften_total");

        // 3. PSP_A heals; after the wait the breaker goes HALF_OPEN and the probes it permits are routed to it.
        chaos("PSP_A", Map.of());
        await().atMost(Duration.ofSeconds(10)).until(() -> a.getState() == CircuitBreaker.State.HALF_OPEN);
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            pay("424242");
            return a.getState() == CircuitBreaker.State.CLOSED;
        });

        // 4. The HALF_OPEN -> CLOSED hook halves beta (floor 1.0) on the global and contextual keys.
        await().atMost(Duration.ofSeconds(5)).until(() -> counterSum("paymesh_bandit_soften_total") > softenedBefore);
        assertThat(meters.find("paymesh_bandit_soften_total").tag("result", "ok").tag("psp", "PSP_A").counter())
                .isNotNull();
        double softened = beta(BanditStore.globalKey(PspId.PSP_A));
        assertThat(softened).isLessThanOrEqualTo(Math.max(1.0, globalBeta * 0.5) + 1e-9);

        // 5. Traffic comes back to PSP_A.
        List<UUID> after = parallel(4, calls(40));
        long onA = after.stream().filter(id -> firstPsp(id).equals("PSP_A")).count();
        System.out.printf("Gate M3-3: OPEN after %d payments, 16/16 skipped PSP_A while OPEN, beta %.2f -> %.2f, "
                + "PSP_A share after recovery %d/40%n", sent, globalBeta, softened, onA);
        assertThat(onA).isGreaterThanOrEqualTo(20);
    }

    @Test
    @DisplayName("Gate M3-3: bandit-soften.lua sets beta = max(1, beta * 0.5) on the global key and every active BIN key")
    void softenScriptMath() {
        bandit.reset();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 9; i++) {
            bandit.record(UUID.randomUUID().toString(), PspId.PSP_B, "411111", "INR", OutcomeCategory.RETRYABLE_FAILURE, 30, now);
        }
        bandit.record(UUID.randomUUID().toString(), PspId.PSP_B, "424242", "INR", OutcomeCategory.SUCCEEDED, 30, now);
        double g = beta(BanditStore.globalKey(PspId.PSP_B));
        double c1 = beta(BanditStore.ctxKey("411111", "INR", PspId.PSP_B));
        double c2 = beta(BanditStore.ctxKey("424242", "INR", PspId.PSP_B));
        assertThat(g).isEqualTo(10.0);
        assertThat(c1).isEqualTo(10.0);
        assertThat(c2).isEqualTo(1.0);

        assertThat(bandit.soften(PspId.PSP_B)).isEqualTo(3);
        assertThat(beta(BanditStore.globalKey(PspId.PSP_B))).isCloseTo(5.0, within(1e-12));
        assertThat(beta(BanditStore.ctxKey("411111", "INR", PspId.PSP_B))).isCloseTo(5.0, within(1e-12));
        assertThat(beta(BanditStore.ctxKey("424242", "INR", PspId.PSP_B))).isEqualTo(1.0); // floor
        assertThat(bandit.soften(PspId.PSP_C)).isZero(); // nothing to soften, nothing created
        assertThat(redis.hasKey(BanditStore.globalKey(PspId.PSP_C))).isFalse();
    }

    private void seed(PspId psp, int successes, int failures) {
        long now = System.currentTimeMillis();
        for (String bin : new String[] {"411111", "424242"}) {
            for (int i = 0; i < successes; i++) {
                bandit.record(UUID.randomUUID().toString(), psp, bin, "INR", OutcomeCategory.SUCCEEDED, 25, now);
            }
            for (int i = 0; i < failures; i++) {
                bandit.record(UUID.randomUUID().toString(), psp, bin, "INR", OutcomeCategory.RETRYABLE_FAILURE, 25, now);
            }
        }
    }

    private double beta(String key) {
        Object v = redis.opsForHash().get(key, "beta");
        return v == null ? Double.NaN : Double.parseDouble(v.toString());
    }

    private List<Callable<UUID>> calls(int n) {
        return IntStream.range(0, n).<Callable<UUID>>mapToObj(i -> () -> pay(i % 2 == 0 ? "411111" : "424242")).toList();
    }
}
