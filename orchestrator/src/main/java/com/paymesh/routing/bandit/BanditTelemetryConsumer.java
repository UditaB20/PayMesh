package com.paymesh.routing.bandit;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.persistence.OutboxWriter;
import com.paymesh.psp.PspId;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Feeds {@code payment.attempt.telemetry} (Debezium outbox, via Redpanda) into the Redis bandit state.
 * Learning is fully asynchronous: the checkout thread only ever reads bandit state.
 *
 * <p>An attempt can emit telemetry more than once (sync outcome, then webhook, reconciler or refund
 * updates). {@code bandit-update.lua} dedups by attempt id, so only the first observation with a final
 * outcome counts. The outcome is the classified {@code outcomeCategory}; when a webhook settled the attempt
 * before the synchronous response was classified, it is derived from {@code attemptStatus} instead (without
 * latency). Events with no final outcome yet (AUTHORIZED, ATTEMPT_UNKNOWN) are skipped without being marked
 * as seen.
 */
@Component
@ConditionalOnExpression("${paymesh.messaging.enabled:false} and ${paymesh.bandit.enabled:true}")
public class BanditTelemetryConsumer {

    private static final Logger log = LoggerFactory.getLogger(BanditTelemetryConsumer.class);

    private final BanditStore store;
    private final JsonMapper json;
    private final MeterRegistry meters;

    public BanditTelemetryConsumer(BanditStore store, JsonMapper json, MeterRegistry meters) {
        this.store = store;
        this.json = json;
        this.meters = meters;
    }

    @KafkaListener(id = "paymesh-bandit", groupId = "${paymesh.bandit.group-id:paymesh-bandit}",
            topics = "paymesh." + OutboxWriter.PAYMENT_ATTEMPT_TELEMETRY)
    public void onTelemetry(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            return;
        }
        JsonNode e = json.readTree(record.value());
        String outcome = text(e, "outcomeCategory");
        if (outcome == null) {
            outcome = outcomeOfStatus(text(e, "attemptStatus"));
        }
        String attemptId = text(e, "attemptId");
        if (outcome == null || attemptId == null) {
            meters.counter("paymesh_bandit_updates_total", "result", "SKIPPED").increment();
            return;
        }
        long latency = e.hasNonNull("latencyMs") ? e.get("latencyMs").asLong() : -1;
        BanditStore.UpdateResult result = store.record(attemptId, PspId.valueOf(text(e, "pspId")),
                text(e, "cardBin"), text(e, "currency"), OutcomeCategory.valueOf(outcome), latency);
        meters.counter("paymesh_bandit_updates_total", "result", result.name()).increment();
        log.debug("bandit {} attempt={} psp={} bin={} outcome={} latency={}", result, attemptId, text(e, "pspId"),
                text(e, "cardBin"), outcome, latency);
    }

    /** Outcome implied by a settled attempt status, or null if the attempt is not settled yet. */
    static String outcomeOfStatus(String attemptStatus) {
        if (attemptStatus == null) {
            return null;
        }
        return switch (attemptStatus) {
            case "SUCCEEDED" -> OutcomeCategory.SUCCEEDED.name();
            case "HARD_DECLINED" -> OutcomeCategory.HARD_DECLINE.name();
            case "FAILED_RETRYABLE" -> OutcomeCategory.RETRYABLE_FAILURE.name();
            default -> null;
        };
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }
}
