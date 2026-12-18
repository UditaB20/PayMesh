package com.paymesh.m3;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditStore;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

class AdminStrategyToggleIT extends M3IntegrationSupport {

    @Test
    @DisplayName("Gate M3-4: the routing strategy switches live and every payment records the strategy that routed it")
    void strategySwitchesLiveAndIsRecordedPerPayment() throws Exception {
        JsonNode current = json(admin("GET", "/routing-strategy", null));
        assertThat(current.get("strategy").asString()).isEqualTo("DISCOUNTED_CTX_TS");
        assertThat(current.get("default").asString()).isEqualTo("DISCOUNTED_CTX_TS");

        for (String strategy : new String[] {"STATIC", "VANILLA_TS", "DISCOUNTED_CTX_TS"}) {
            HttpResponse<String> put = admin("PUT", "/routing-strategy", Map.of("strategy", strategy));
            assertThat(put.statusCode()).isEqualTo(200);
            assertThat(json(admin("GET", "/routing-strategy", null)).get("strategy").asString()).isEqualTo(strategy);
            UUID payment = pay("424242");
            assertThat(paymentStatus(payment)).isEqualTo("SUCCEEDED");
            assertThat(jdbc.sql("SELECT routing_strategy FROM payments WHERE id = :id").param("id", payment)
                    .query(String.class).single()).isEqualTo(strategy);
            if (strategy.equals("STATIC")) {
                assertThat(firstPsp(payment)).isEqualTo("PSP_A");
            }
        }
        assertThat(meters.find("paymesh_router_selections_total").tag("strategy", "VANILLA_TS").counters()).isNotEmpty();
        assertThat(meters.find("paymesh_payments_total").tag("strategy", "STATIC").tag("status", "SUCCEEDED").counter())
                .isNotNull();
    }

    @Test
    @DisplayName("Gate M3-4: an unknown strategy is rejected with 400 and leaves the live strategy unchanged")
    void invalidStrategyIsRejected() throws Exception {
        for (Object body : new Object[] {Map.of("strategy", "EPSILON_GREEDY"), Map.of("strategy", ""), Map.of()}) {
            HttpResponse<String> r = admin("PUT", "/routing-strategy", body);
            assertThat(r.statusCode()).isEqualTo(400);
            assertThat(json(r).get("code").asString()).isEqualTo("invalid_strategy");
        }
        assertThat(json(admin("GET", "/routing-strategy", null)).get("strategy").asString()).isEqualTo("DISCOUNTED_CTX_TS");
    }

    @Test
    @DisplayName("Gate M3-4: bandit-state shows posteriors and breakers; reset-routing-state clears Redis and closes breakers")
    void stateInspectionAndReset() throws Exception {
        bandit.record(UUID.randomUUID().toString(), PspId.PSP_B, "411111", "INR", OutcomeCategory.SUCCEEDED, 42);
        breakers.breaker(PspId.PSP_C).transitionToOpenState();

        JsonNode state = banditState();
        assertThat(state.get("strategy").asString()).isEqualTo("DISCOUNTED_CTX_TS");
        assertThat(state.get("breakers").get("PSP_C").get("state").asString()).isEqualTo("OPEN");
        JsonNode keys = state.get("keys");
        assertThat(keys.get(BanditStore.ctxKey("411111", "INR", PspId.PSP_B)).get("alpha").asDouble()).isEqualTo(3.0);
        assertThat(keys.get(BanditStore.globalKey(PspId.PSP_B)).get("ema_latency_ms").asDouble())
                .isEqualTo(0.2 * 42 + 0.8 * 150);
        assertThat(keys.get(BanditStore.vanillaKey(PspId.PSP_B))).isNotNull();
        assertThat(keys.get(BanditStore.binsKey(PspId.PSP_B)).get("members").get(0).asString()).isEqualTo("411111:INR");
        assertThat(keys.propertyNames().stream().filter(k -> k.startsWith("bandit:seen:"))).isEmpty();

        JsonNode reset = json(admin("POST", "/reset-routing-state", null));
        assertThat(reset.get("deletedKeys").asLong()).isGreaterThanOrEqualTo(5);
        assertThat(redis.keys("bandit:*")).isEmpty();
        assertThat(breakers.state(PspId.PSP_C)).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(banditState().get("keys").isEmpty()).isTrue();
    }
}
