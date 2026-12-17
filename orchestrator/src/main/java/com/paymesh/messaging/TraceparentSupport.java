package com.paymesh.messaging;

import java.util.Optional;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Formats the active span as a W3C {@code traceparent} ({@code 00-<trace-id>-<span-id>-<flags>}), which
 * {@link com.paymesh.persistence.OutboxWriter} stores in {@code outbox_events.traceparent}. Debezium copies
 * the column into a Kafka record header, so the consumer span continues the very same trace.
 */
@Component
public class TraceparentSupport {

    private final ObjectProvider<Tracer> tracer;

    public TraceparentSupport(ObjectProvider<Tracer> tracer) {
        this.tracer = tracer;
    }

    public Optional<String> current() {
        Tracer t = tracer.getIfAvailable();
        if (t == null) {
            return Optional.empty();
        }
        Span span = t.currentSpan();
        if (span == null || span.isNoop()) {
            return Optional.empty();
        }
        TraceContext ctx = span.context();
        boolean sampled = Boolean.TRUE.equals(ctx.sampled());
        return Optional.of("00-" + ctx.traceId() + "-" + ctx.spanId() + (sampled ? "-01" : "-00"));
    }

    /** Current trace id, if a span is active. */
    public Optional<String> currentTraceId() {
        Tracer t = tracer.getIfAvailable();
        Span span = t == null ? null : t.currentSpan();
        return span == null || span.isNoop() ? Optional.empty() : Optional.of(span.context().traceId());
    }

    /** Trace id of a W3C traceparent header value, or empty if it is not one. */
    public static Optional<String> traceIdOf(String traceparent) {
        if (traceparent == null) {
            return Optional.empty();
        }
        String[] parts = traceparent.trim().split("-");
        return parts.length == 4 && parts[1].length() == 32 ? Optional.of(parts[1]) : Optional.empty();
    }
}
