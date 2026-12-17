package com.paymesh.m2;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.paymesh.messaging.ConsumedEvent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Gate 4 (split-brain auto-refund): a payment that failed over from attempt_1 (PSP_A) to attempt_2 (PSP_B)
 * learns late that attempt_1 captured too. Exactly one compensating refund runs, and net charges are 1.
 */
class SplitBrainRefundIT extends M2IntegrationSupport {

    @Test
    @DisplayName("Gate 4: late CAPTURED webhook (+ concurrent duplicate + redelivery) for attempt_1 refunds it exactly once")
    void lateCaptureWebhookTriggersExactlyOneRefund() throws Exception {
        double refundsBefore = counterSum("paymesh_split_brain_refunds");
        // PSP_A: the request looks lost (504, inquiry NOT_FOUND) but is captured 3s later ("ghost").
        // Its webhooks are held so the test controls the late delivery.
        chaos("PSP_A", Map.of("ghostCaptureRate", 1.0, "dropDelayMs", 3_000, "webhookUrl", ""));

        HttpResponse<String> response = postPayment(49_900);
        assertThat(response.statusCode()).isEqualTo(200);
        UUID paymentId = UUID.fromString(json(response).get("paymentId").asString());
        List<Map<String, Object>> attempts = attempts(paymentId);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("psp_id")).isEqualTo("PSP_A");
        assertThat(attempts.get(0).get("status")).isEqualTo("FAILED_RETRYABLE");
        assertThat(attempts.get(1).get("psp_id")).isEqualTo("PSP_B");
        assertThat(attempts.get(1).get("status")).isEqualTo("SUCCEEDED");
        UUID attempt1 = (UUID) attempts.get(0).get("id");
        UUID attempt2 = (UUID) attempts.get(1).get("id");

        // The ghost charge lands on PSP_A: the customer is now charged twice.
        await().atMost(Duration.ofSeconds(10)).until(() -> stats("PSP_A").get("capturedNow").asLong() == 1);
        assertThat(stats("PSP_B").get("capturedNow").asLong()).isEqualTo(1);

        // Late CAPTURED webhook for attempt_1, delivered twice concurrently (same providerEventId) ...
        String key = (String) attempts.get(0).get("psp_attempt_key");
        String webhookUrl = base() + "/v1/webhooks/PSP_A";
        JsonNode deliveries = emitWebhook("PSP_A", Map.of("pspAttemptKey", key, "eventType", "CAPTURED",
                "copies", 2, "concurrent", true, "webhookUrl", webhookUrl));
        assertThat(deliveries).hasSize(2);
        List<String> dispositions = List.of(
                JSON.readTree(deliveries.get(0).get("responseBody").asString()).get("disposition").asString(),
                JSON.readTree(deliveries.get(1).get("responseBody").asString()).get("disposition").asString());
        assertThat(dispositions).containsExactlyInAnyOrder("REFUND_TRIGGERED", "DUPLICATE");
        // ... and a PSP redelivery under a new providerEventId, racing the refund.
        emitWebhook("PSP_A", Map.of("pspAttemptKey", key, "eventType", "CAPTURED", "webhookUrl", webhookUrl));

        await().atMost(Duration.ofSeconds(15)).until(() -> "COMPLETED".equals(refundStatus(paymentId)));
        List<Map<String, Object>> refunds = refunds(paymentId);
        assertThat(refunds).hasSize(1);
        assertThat(refunds.getFirst().get("duplicate_attempt_id")).isEqualTo(attempt1);
        assertThat(refunds.getFirst().get("psp_id")).isEqualTo("PSP_A");
        assertThat(refunds.getFirst().get("reason")).isEqualTo("SPLIT_BRAIN");
        assertThat(refunds.getFirst().get("refund_reference")).isNotNull();

        assertThat(stats("PSP_A").get("refunds").asLong()).as("refund calls that moved money on PSP_A").isEqualTo(1);
        long netCharges = 0;
        for (String psp : PSPS) {
            netCharges += stats(psp).get("capturedNow").asLong();
        }
        assertThat(netCharges).as("net active charges").isEqualTo(1);
        assertThat(counterSum("paymesh_split_brain_refunds") - refundsBefore).isEqualTo(1.0);

        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.sql("SELECT winning_attempt_id FROM payments WHERE id = :id").param("id", paymentId)
                .query(UUID.class).single()).isEqualTo(attempt2);
        await().atMost(Duration.ofSeconds(10)).until(() -> "REFUNDED".equals(attempts(paymentId).get(0).get("status")));
        assertThat(attempts(paymentId).get(1).get("status")).isEqualTo("SUCCEEDED");
        await().atMost(Duration.ofSeconds(30)).until(() -> consumedFor(paymentId).stream()
                .map(ConsumedEvent::eventType).anyMatch("CompensatingRefundCompleted"::equals));

        // Prometheus exposition carries the counter.
        HttpResponse<String> prometheus = send(HttpRequest.newBuilder(URI.create(base() + "/actuator/prometheus")).GET().build());
        assertThat(prometheus.body()).contains("paymesh_split_brain_refunds_total");
    }

    @Test
    @DisplayName("Gate 4: the reconciler discovering a captured duplicate attempt also refunds it exactly once")
    void reconcilerDiscoveredDuplicateIsRefunded() throws Exception {
        HttpResponse<String> response = postPayment(12_300); // succeeds on PSP_A, attempt #1
        assertThat(response.statusCode()).isEqualTo(200);
        UUID paymentId = UUID.fromString(json(response).get("paymentId").asString());

        // Craft the split brain the reconciler must catch: an ATTEMPT_UNKNOWN attempt #2 on PSP_B that
        // actually captured (charged directly on the simulator with that attempt's idempotency key).
        chaos("PSP_B", Map.of("webhookUrl", ""));
        UUID attempt2 = UUID.randomUUID();
        String key2 = paymentId + ":2";
        jdbc.sql("""
                        INSERT INTO payment_attempts (id, payment_id, attempt_number, psp_id, psp_attempt_key, status,
                                                      outcome_category, next_reconcile_at)
                        VALUES (:id, :pid, 2, 'PSP_B', :key, 'ATTEMPT_UNKNOWN', 'AMBIGUOUS_TIMEOUT', now())""")
                .param("id", attempt2).param("pid", paymentId).param("key", key2).update();
        HttpResponse<String> charge = send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/psp/PSP_B/authorize"))
                .header("Content-Type", "application/json").header("Idempotency-Key", key2)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("amountMinor", 12_300,
                        "currency", "INR", "cardBin", "424242", "cardToken", "tok_dup"))))
                .build());
        assertThat(charge.statusCode()).isEqualTo(200);

        await().atMost(Duration.ofSeconds(15)).until(() -> "COMPLETED".equals(refundStatus(paymentId)));
        assertThat(refunds(paymentId)).hasSize(1);
        assertThat(refunds(paymentId).getFirst().get("duplicate_attempt_id")).isEqualTo(attempt2);
        assertThat(stats("PSP_B").get("refunds").asLong()).isEqualTo(1);
        assertThat(stats("PSP_A").get("capturedNow").asLong() + stats("PSP_B").get("capturedNow").asLong()).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
    }

    private String refundStatus(UUID paymentId) {
        return jdbc.sql("SELECT status FROM compensating_refunds WHERE payment_id = :id").param("id", paymentId)
                .query(String.class).optional().orElse(null);
    }

    private List<Map<String, Object>> refunds(UUID paymentId) {
        return jdbc.sql("SELECT * FROM compensating_refunds WHERE payment_id = :id").param("id", paymentId)
                .query().listOfRows();
    }
}
