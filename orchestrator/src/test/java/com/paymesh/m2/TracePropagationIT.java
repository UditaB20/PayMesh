package com.paymesh.m2;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import com.paymesh.messaging.ConsumedEvent;
import com.paymesh.messaging.TraceparentSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Gate 5 (trace propagation): POST /v1/payments -> TX-2 writes the active traceparent into outbox_events
 * -> Debezium puts it in the Kafka header -> the Redpanda consumer span continues the same traceId.
 */
class TracePropagationIT extends M2IntegrationSupport {

    @Test
    @DisplayName("Gate 5: the Redpanda consumer continues the exact traceId of the originating POST /v1/payments")
    void consumerContinuesTheHttpRequestTrace() throws Exception {
        chaos("PSP_A", Map.of("webhookUrl", ""));
        String traceId = randomHex(16);
        String traceparent = "00-" + traceId + "-" + randomHex(8) + "-01";

        HttpResponse<String> response = postPayment("trace-" + UUID.randomUUID(), 2_500, traceparent);
        assertThat(response.statusCode()).isEqualTo(200);
        UUID paymentId = UUID.fromString(json(response).get("paymentId").asString());

        await().atMost(Duration.ofSeconds(30)).until(() -> consumedFor(paymentId).size() >= 2);
        List<ConsumedEvent> events = consumedFor(paymentId);
        assertThat(events).extracting(ConsumedEvent::topic)
                .contains("paymesh.payment.state.changed", "paymesh.payment.attempt.telemetry");
        for (ConsumedEvent e : events) {
            assertThat(TraceparentSupport.traceIdOf(e.traceparentHeader())).as("Kafka traceparent header").hasValue(traceId);
            assertThat(e.consumerTraceId()).as("consumer span traceId").isEqualTo(traceId);
        }
        System.out.printf("Gate 5: HTTP traceId %s == consumer traceId on %d events%n", traceId, events.size());
    }

    @Test
    @DisplayName("Gate 5: without an inbound traceparent the server-side trace still flows end to end")
    void serverGeneratedTraceFlowsToConsumer() throws Exception {
        chaos("PSP_A", Map.of("webhookUrl", ""));
        HttpResponse<String> response = postPayment("trace-" + UUID.randomUUID(), 2_600, null);
        assertThat(response.statusCode()).isEqualTo(200);
        UUID paymentId = UUID.fromString(json(response).get("paymentId").asString());

        await().atMost(Duration.ofSeconds(30)).until(() -> consumedFor(paymentId).size() >= 2);
        List<ConsumedEvent> events = consumedFor(paymentId);
        String traceId = TraceparentSupport.traceIdOf(events.getFirst().traceparentHeader()).orElseThrow();
        assertThat(events).allSatisfy(e -> {
            assertThat(TraceparentSupport.traceIdOf(e.traceparentHeader())).hasValue(traceId);
            assertThat(e.consumerTraceId()).isEqualTo(traceId);
        });
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        ThreadLocalRandom.current().nextBytes(b);
        b[0] |= 1; // never all-zero (invalid in W3C)
        return HexFormat.of().formatHex(b);
    }
}
