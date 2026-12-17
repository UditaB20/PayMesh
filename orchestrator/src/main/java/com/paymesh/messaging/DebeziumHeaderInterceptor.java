package com.paymesh.messaging;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import org.apache.kafka.clients.consumer.ConsumerInterceptor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * Kafka-client interceptor that turns Debezium Server's JSON-encoded string headers ({@code "00-...-01"},
 * quotes included) back into plain strings. It runs inside {@code poll()}, before Spring Kafka's listener
 * observation reads the W3C {@code traceparent} header, so the consumer span continues the producer's trace.
 * Headers that are already plain are left untouched. If a header appears twice (for example a {@code traceparent}
 * added by tracing inside Debezium Server's Kafka producer), the JSON-quoted outbox value is kept.
 */
public class DebeziumHeaderInterceptor implements ConsumerInterceptor<Object, Object> {

    static final Set<String> HEADERS = Set.of("traceparent", "tracestate", "eventType", "id");

    @Override
    public ConsumerRecords<Object, Object> onConsume(ConsumerRecords<Object, Object> records) {
        for (ConsumerRecord<Object, Object> record : records) {
            normalize(record.headers());
        }
        return records;
    }

    static void normalize(Headers headers) {
        for (String name : HEADERS) {
            String chosen = null;
            String fallback = null;
            for (Header header : headers.headers(name)) {
                if (header.value() == null) {
                    continue;
                }
                String raw = new String(header.value(), StandardCharsets.UTF_8);
                String unquoted = unquote(raw);
                if (unquoted != null && chosen == null) {
                    chosen = unquoted;
                } else if (fallback == null) {
                    fallback = raw;
                }
            }
            // A JSON-quoted value is the one the outbox EventRouter wrote. Any plain duplicate was added
            // later by producer-side instrumentation and would start a new trace, so the outbox value wins.
            if (chosen != null) {
                headers.remove(name);
                headers.add(name, chosen.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /** The content of a JSON string literal without escapes, or null if {@code value} is not one. */
    static String unquote(String value) {
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            String inner = value.substring(1, value.length() - 1);
            return inner.indexOf('"') < 0 && inner.indexOf('\\') < 0 ? inner : null;
        }
        return null;
    }

    @Override
    public void onCommit(Map<TopicPartition, OffsetAndMetadata> offsets) {
    }

    @Override
    public void close() {
    }

    @Override
    public void configure(Map<String, ?> configs) {
    }
}
