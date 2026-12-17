package com.paymesh.m2;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.paymesh.core.AttemptRank;
import com.paymesh.core.AttemptStatus;
import com.paymesh.messaging.ConsumedEvent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Gate 2 (webhook chaos): signatures are enforced, duplicates are absorbed by the processed_webhooks
 * primary key, and out-of-order delivery never regresses an attempt or repeats a payment transition.
 */
class WebhookChaosIT extends M2IntegrationSupport {

    @Test
    @DisplayName("Gate 2: invalid, missing or foreign HMAC signatures get 401 and touch nothing")
    void invalidSignaturesAreRejected() throws Exception {
        String eventId = "evt_sig_" + UUID.randomUUID();
        byte[] body = JSON.writeValueAsBytes(Map.of("providerEventId", eventId, "pspAttemptKey", "nope:1",
                "eventType", "CAPTURED", "eventTimestamp", Instant.now().toString()));

        assertThat(postWebhook("PSP_A", body, null).statusCode()).as("missing").isEqualTo(401);
        assertThat(postWebhook("PSP_A", body, "deadbeef").statusCode()).as("wrong").isEqualTo(401);
        assertThat(postWebhook("PSP_A", body, "not-hex").statusCode()).as("malformed").isEqualTo(401);
        assertThat(postWebhook("PSP_A", body, sign("PSP_B", body)).statusCode()).as("other PSP's secret").isEqualTo(401);
        byte[] tampered = new String(body, StandardCharsets.UTF_8).replace("CAPTURED", "REFUNDED")
                .getBytes(StandardCharsets.UTF_8);
        assertThat(postWebhook("PSP_A", tampered, sign("PSP_A", body)).statusCode()).as("tampered body").isEqualTo(401);
        assertThat(postWebhook("PSP_X", body, sign("PSP_A", body)).statusCode()).as("unknown PSP").isEqualTo(401);
        assertThat(jdbc.sql("SELECT count(*) FROM processed_webhooks WHERE provider_event_id = :id")
                .param("id", eventId).query(Long.class).single()).isZero();

        // The correctly signed one is accepted (and recorded as UNKNOWN_ATTEMPT).
        HttpResponse<String> ok = postWebhook("PSP_A", body, sign("PSP_A", body));
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(json(ok).get("disposition").asString()).isEqualTo("UNKNOWN_ATTEMPT");
    }

    @Test
    @DisplayName("Gate 2: CAPTURED delivered before AUTHORIZED (each twice) beats the sync response; no regression")
    void capturedBeforeAuthorizedIsMonotonic() throws Exception {
        // Webhooks reversed and duplicated, and the authorize response held back so they arrive first.
        chaos("PSP_A", Map.of("outOfOrderWebhookRate", 1.0, "duplicateWebhookRate", 1.0,
                "postProcessingLatencyMs", 800));

        HttpResponse<String> r = postPayment(7_700);
        assertThat(r.statusCode()).isEqualTo(200);
        UUID paymentId = UUID.fromString(json(r).get("paymentId").asString());
        UUID attemptId = (UUID) attempts(paymentId).getFirst().get("id");

        await().atMost(Duration.ofSeconds(10)).until(() -> stats("PSP_A").get("webhooksDelivered").asLong() >= 4);
        List<Map<String, Object>> rows = webhookRows(attemptId);
        assertThat(rows).hasSize(2); // 4 deliveries, 2 distinct provider events
        assertThat(rows.get(0).get("event_type")).isEqualTo("CAPTURED");
        assertThat(rows.get(0).get("disposition")).isEqualTo("APPLIED");
        assertThat(rows.get(1).get("event_type")).isEqualTo("AUTHORIZED");
        assertThat(rows.get(1).get("disposition")).isEqualTo("IGNORED_REGRESSION");

        assertThat(attempts(paymentId).getFirst().get("status")).isEqualTo("SUCCEEDED");
        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        await().atMost(Duration.ofSeconds(30)).until(() -> stateEvents(paymentId).size() >= 1);
        Thread.sleep(1_000); // allow any (wrong) second transition to surface
        assertThat(stateEvents(paymentId)).extracting(ConsumedEvent::eventType).containsExactly("PaymentSucceeded");
    }

    @Test
    @DisplayName("Gate 2: 30% duplicate + 20% out-of-order webhook burst gives monotonic states and single transitions")
    void duplicateAndOutOfOrderBurst() throws Exception {
        for (String psp : PSPS) {
            chaos(psp, Map.of("duplicateWebhookRate", 0.3, "outOfOrderWebhookRate", 0.2,
                    "softDeclineRate", psp.equals("PSP_A") ? 0.15 : 0.0,
                    "postProcessingLatencyMs", 40, "baseLatencyMs", 10));
        }
        int n = 120;
        List<HttpResponse<String>> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> postPayment(1_000)));
            }
            for (Future<HttpResponse<String>> f : futures) {
                responses.add(f.get());
            }
        }
        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(200));
        List<UUID> paymentIds = uuids(responses);

        // Wait for the simulator to finish delivering (including duplicates).
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).until(() -> {
            long a = totalDelivered();
            Thread.sleep(700);
            return a == totalDelivered();
        });
        long duplicated = 0;
        long reordered = 0;
        for (String psp : PSPS) {
            duplicated += stats(psp).get("webhooksDuplicated").asLong();
            reordered += stats(psp).get("webhooksReordered").asLong();
            assertThat(stats(psp).get("webhooksFailed").asLong()).isZero();
        }
        assertThat(duplicated).as("duplicates injected").isGreaterThan(10);
        assertThat(reordered).as("reorders injected").isGreaterThan(5);

        int regressionsIgnored = 0;
        for (UUID paymentId : paymentIds) {
            assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
            for (Map<String, Object> attempt : attempts(paymentId)) {
                UUID attemptId = (UUID) attempt.get("id");
                List<Map<String, Object>> rows = webhookRows(attemptId);
                // Exactly one row per distinct provider event: duplicates never produced a second row.
                assertThat(rows).extracting(row -> row.get("provider_event_id")).doesNotHaveDuplicates();
                // APPLIED transitions, in processing order, only ever climb in rank.
                int lastRank = 0;
                for (Map<String, Object> row : rows) {
                    if ("APPLIED".equals(row.get("disposition"))) {
                        int rank = AttemptRank.of(statusFor((String) row.get("event_type")));
                        assertThat(rank).as("rank of applied %s", row.get("event_type")).isGreaterThan(lastRank);
                        lastRank = rank;
                    }
                    if ("IGNORED_REGRESSION".equals(row.get("disposition"))) {
                        regressionsIgnored++;
                    }
                }
                // The final state is the PSP's truth for that attempt.
                String expected = attemptNumber(attempt) == attempts(paymentId).size() ? "SUCCEEDED" : "FAILED_RETRYABLE";
                assertThat(attempt.get("status")).isEqualTo(expected);
            }
        }
        // The full attempt history, as published on payment.attempt.telemetry (one partition per payment, so
        // offsets give the commit order): every attempt only ever climbs in rank, whoever wrote the change
        // (request thread or webhook). This is what catches a lost update that overwrites a newer state.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> paymentIds.forEach(id ->
                assertThat(telemetry(id)).hasSizeGreaterThanOrEqualTo(attempts(id).size())));
        int transitions = 0;
        for (UUID paymentId : paymentIds) {
            Map<String, List<String>> history = new java.util.LinkedHashMap<>();
            for (ConsumedEvent e : telemetry(paymentId)) {
                tools.jackson.databind.JsonNode p = JSON.readTree(e.payload());
                history.computeIfAbsent(p.get("attemptId").asString(), k -> new ArrayList<>())
                        .add(p.get("attemptStatus").asString());
            }
            for (Map.Entry<String, List<String>> h : history.entrySet()) {
                int last = 0;
                for (String status : h.getValue()) {
                    int rank = AttemptRank.of(AttemptStatus.valueOf(status));
                    assertThat(rank).as("attempt %s history %s", h.getKey(), h.getValue()).isGreaterThan(last);
                    last = rank;
                    transitions++;
                }
            }
        }
        // The synchronous response never shows a settled payment with a stale attempt.
        for (HttpResponse<String> r : responses) {
            tools.jackson.databind.JsonNode body = json(r);
            tools.jackson.databind.JsonNode attempts = body.get("attempts");
            assertThat(attempts.get(attempts.size() - 1).get("status").asString()).as(r.body()).isEqualTo("SUCCEEDED");
        }

        // Each payment transitioned once: one PaymentSucceeded event, never repeated.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> paymentIds.forEach(id ->
                assertThat(stateEvents(id)).hasSize(1)));
        paymentIds.forEach(id -> assertThat(stateEvents(id)).extracting(ConsumedEvent::eventType)
                .containsExactly("PaymentSucceeded"));
        System.out.printf("Gate 2: %d payments, %d duplicate deliveries, %d reordered charges, %d regressions ignored, "
                + "%d monotonic attempt transitions%n", n, duplicated, reordered, regressionsIgnored, transitions);
    }

    private long totalDelivered() throws Exception {
        long total = 0;
        for (String psp : PSPS) {
            total += stats(psp).get("webhooksDelivered").asLong() + stats(psp).get("webhooksFailed").asLong();
        }
        return total;
    }

    private List<Map<String, Object>> webhookRows(UUID attemptId) {
        return jdbc.sql("""
                        SELECT provider_event_id, event_type, disposition FROM processed_webhooks
                         WHERE payment_attempt_id = :id ORDER BY received_at, provider_event_id""")
                .param("id", attemptId).query().listOfRows();
    }

    private List<ConsumedEvent> stateEvents(UUID paymentId) {
        return consumedFor(paymentId).stream().filter(e -> e.topic().equals("paymesh.payment.state.changed")).toList();
    }

    private List<ConsumedEvent> telemetry(UUID paymentId) {
        return consumedFor(paymentId).stream().filter(e -> e.topic().equals("paymesh.payment.attempt.telemetry"))
                .sorted(java.util.Comparator.comparingLong(ConsumedEvent::offset)).toList();
    }

    private static int attemptNumber(Map<String, Object> attempt) {
        return ((Number) attempt.get("attempt_number")).intValue();
    }

    private static AttemptStatus statusFor(String eventType) {
        return switch (eventType) {
            case "AUTHORIZED" -> AttemptStatus.AUTHORIZED;
            case "CAPTURED" -> AttemptStatus.SUCCEEDED;
            case "FAILED" -> AttemptStatus.FAILED_RETRYABLE;
            case "REFUNDED" -> AttemptStatus.REFUNDED;
            default -> throw new IllegalArgumentException(eventType);
        };
    }
}
