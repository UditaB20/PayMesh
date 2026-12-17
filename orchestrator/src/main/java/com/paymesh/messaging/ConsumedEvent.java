package com.paymesh.messaging;

import java.time.Instant;

/**
 * One record consumed from Redpanda, as seen by {@link PaymentEventsConsumer}.
 *
 * @param traceparentHeader the raw {@code traceparent} Kafka header written by Debezium
 * @param consumerTraceId   trace id of the consumer span (continued from the header when present)
 */
public record ConsumedEvent(String topic, int partition, long offset, String key, String eventId, String eventType,
                            String traceparentHeader, String consumerTraceId, String payload, boolean nullValue,
                            Instant consumedAt) {
}
