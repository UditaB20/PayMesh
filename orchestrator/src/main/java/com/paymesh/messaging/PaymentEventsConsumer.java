package com.paymesh.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import com.paymesh.persistence.OutboxWriter;

import io.micrometer.core.instrument.MeterRegistry;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes the three CDC topics produced by Debezium's outbox EventRouter. For Milestone 2 it writes a
 * structured audit log line, counts events in Micrometer, and records the consumer span's trace id so
 * end-to-end propagation (HTTP request, TX-2, WAL, Redpanda, here) can be verified. Spring Kafka's
 * observation support extracts the W3C {@code traceparent} record header before this method runs.
 */
@Component
@ConditionalOnProperty(name = "paymesh.messaging.enabled", havingValue = "true")
public class PaymentEventsConsumer {

    private static final Logger audit = LoggerFactory.getLogger("paymesh.audit");

    private final ConsumedEventLog eventLog;
    private final TraceparentSupport tracing;
    private final MeterRegistry meters;

    public PaymentEventsConsumer(ConsumedEventLog eventLog, TraceparentSupport tracing, MeterRegistry meters) {
        this.eventLog = eventLog;
        this.tracing = tracing;
        this.meters = meters;
    }

    @KafkaListener(id = "paymesh-cdc-audit", groupId = "${paymesh.messaging.group-id:paymesh-audit}",
            topics = {"paymesh." + OutboxWriter.PAYMENT_STATE_CHANGED,
                    "paymesh." + OutboxWriter.PAYMENT_ATTEMPT_TELEMETRY,
                    "paymesh." + OutboxWriter.PAYMENT_RECONCILE_REQUIRED})
    public void onEvent(ConsumerRecord<String, String> record) {
        String eventType = header(record, "eventType");
        String eventId = header(record, "id");
        String traceparent = header(record, "traceparent");
        String traceId = tracing.currentTraceId().orElse(null);
        ConsumedEvent event = new ConsumedEvent(record.topic(), record.partition(), record.offset(), record.key(),
                eventId, eventType, traceparent, traceId, record.value(), record.value() == null, Instant.now());
        eventLog.add(event);
        meters.counter("paymesh_events_consumed", "topic", record.topic(),
                "eventType", eventType == null ? "none" : eventType).increment();
        audit.info("cdc-event topic={} partition={} offset={} key={} eventId={} eventType={} traceId={} payload={}",
                record.topic(), record.partition(), record.offset(), record.key(), eventId, eventType, traceId,
                record.value());
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header h = record.headers().lastHeader(name);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }
}
