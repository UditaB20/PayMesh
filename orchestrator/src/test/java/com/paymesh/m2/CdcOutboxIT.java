package com.paymesh.m2;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.paymesh.messaging.ConsumedEvent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Gate 1 (CDC outbox): outbox_events stays at 0 rows while every outbox INSERT that reached the WAL is
 * delivered to Redpanda by Debezium exactly as written (clean JSON, payment_id key, eventType and
 * traceparent headers), and the outbox DELETEs produce no tombstones or garbage records.
 */
class CdcOutboxIT extends M2IntegrationSupport {

    private static final Pattern OUTBOX_INSERT = Pattern.compile(
            "table public\\.outbox_events: INSERT: id\\[uuid]:'([0-9a-f-]{36})' aggregatetype\\[character varying]:'([^']+)'"
                    + " aggregateid\\[character varying]:'([^']+)'");

    @Test
    @DisplayName("Gate 1: outbox stays empty while 100% of WAL outbox events reach Redpanda, with no tombstones")
    void everyWalOutboxEventReachesRedpanda() throws Exception {
        // Mixed outcomes: successes, soft declines with failover, hard declines. No webhooks here, so the
        // event set is exactly what the request threads wrote.
        chaos("PSP_A", Map.of("softDeclineRate", 0.3, "hardDeclineRate", 0.1, "webhookUrl", ""));
        chaos("PSP_B", Map.of("webhookUrl", ""));
        chaos("PSP_C", Map.of("webhookUrl", ""));

        String slot = "paymesh_gate1_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        jdbc.sql("SELECT pg_create_logical_replication_slot(:slot, 'test_decoding')").param("slot", slot)
                .query().listOfRows();
        try {
            AtomicBoolean sampling = new AtomicBoolean(true);
            AtomicLong maxOutboxRows = new AtomicLong();
            Thread sampler = Thread.ofVirtual().start(() -> {
                while (sampling.get()) {
                    maxOutboxRows.accumulateAndGet(outboxRows(), Math::max);
                }
            });

            int n = 40;
            List<HttpResponse<String>> responses = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<HttpResponse<String>>> futures = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    futures.add(pool.submit(() -> postPayment(10_000)));
                }
                for (Future<HttpResponse<String>> f : futures) {
                    responses.add(f.get());
                }
            } finally {
                sampling.set(false);
                sampler.join();
            }
            assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isIn(200, 402, 502));
            Set<UUID> paymentIds = new HashSet<>(uuids(responses));
            assertThat(paymentIds).hasSize(n);
            assertThat(maxOutboxRows.get()).as("outbox_events rows observed at any time").isZero();
            assertThat(outboxRows()).isZero();

            // What Debezium reads: every outbox INSERT for these payments in the logically decoded WAL.
            Map<String, String> walEvents = new java.util.HashMap<>(); // event id -> topic suffix
            for (String change : jdbc.sql("SELECT data FROM pg_logical_slot_get_changes(:slot, NULL, NULL)")
                    .param("slot", slot).query(String.class).list()) {
                Matcher m = OUTBOX_INSERT.matcher(change);
                if (m.find() && paymentIds.contains(UUID.fromString(m.group(3)))) {
                    walEvents.put(m.group(1), m.group(2));
                }
            }
            long stateEvents = walEvents.values().stream().filter("payment.state.changed"::equals).count();
            long telemetryEvents = walEvents.values().stream().filter("payment.attempt.telemetry"::equals).count();
            assertThat(stateEvents).as("one terminal state event per payment").isEqualTo(n);
            assertThat(telemetryEvents).as("at least one telemetry event per payment").isGreaterThanOrEqualTo(n);

            // 100% delivery: every WAL event id arrives on Redpanda, and nothing else for these payments.
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(consumedIds(paymentIds))
                    .containsAll(walEvents.keySet()));
            List<ConsumedEvent> ours = consumed.matching(e -> e.key() != null && paymentIds.contains(UUID.fromString(e.key())));
            assertThat(ours.stream().map(ConsumedEvent::eventId).collect(Collectors.toSet()))
                    .isEqualTo(walEvents.keySet());
            System.out.printf("Gate 1: %d payments, %d WAL outbox events (%d state, %d telemetry), %d consumed, outbox rows max=0%n",
                    n, walEvents.size(), stateEvents, telemetryEvents, ours.size());

            for (ConsumedEvent e : ours) {
                assertThat(e.nullValue()).as("tombstone").isFalse();
                assertThat(e.topic()).isEqualTo("paymesh." + walEvents.get(e.eventId()));
                assertThat(e.eventType()).isNotBlank();
                JsonNode payload = JSON.readTree(e.payload());
                assertThat(payload.isObject()).as("clean JSON object payload, no schema envelope").isTrue();
                assertThat(payload.has("schema")).isFalse();
                assertThat(payload.get("paymentId").asString()).as("partition key = payment_id").isEqualTo(e.key());
                if (e.topic().endsWith("payment.attempt.telemetry")) {
                    assertThat(payload.has("pspId") && payload.has("cardBin") && payload.has("currency")
                            && payload.has("outcomeCategory") && payload.has("latencyMs")).isTrue();
                }
            }
            // Same key -> same partition: per-payment ordering holds on every topic.
            Map<String, Long> partitionsPerKeyAndTopic = ours.stream().collect(Collectors.groupingBy(
                    e -> e.key() + "|" + e.topic(),
                    Collectors.collectingAndThen(Collectors.mapping(ConsumedEvent::partition, Collectors.toSet()),
                            set -> (long) set.size())));
            assertThat(partitionsPerKeyAndTopic.values()).containsOnly(1L);

            // No tombstones or null records anywhere on the CDC topics.
            assertThat(consumed.matching(ConsumedEvent::nullValue)).isEmpty();
        } finally {
            jdbc.sql("SELECT pg_drop_replication_slot(:slot)").param("slot", slot).query().listOfRows();
        }
    }

    @Test
    @DisplayName("Gate 1: the Debezium heartbeat keeps writing debezium_heartbeat while the outbox is idle")
    void heartbeatAdvancesWhileIdle() {
        OffsetDateTime first = heartbeat();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(heartbeat()).isAfter(first));
        Map<String, Object> slot = jdbc.sql("""
                        SELECT active, wal_status FROM pg_replication_slots WHERE slot_name = 'paymesh_outbox_slot'""")
                .query().singleRow();
        assertThat(slot.get("active")).isEqualTo(true);
        assertThat(slot.get("wal_status")).isIn("reserved", "extended");
    }

    private OffsetDateTime heartbeat() {
        return jdbc.sql("SELECT ts FROM debezium_heartbeat WHERE id = 1").query(OffsetDateTime.class).single();
    }

    private Set<String> consumedIds(Set<UUID> paymentIds) {
        return consumed.matching(e -> e.key() != null && paymentIds.contains(UUID.fromString(e.key())))
                .stream().map(ConsumedEvent::eventId).collect(Collectors.toSet());
    }
}
