package com.paymesh.messaging;

import java.nio.charset.StandardCharsets;

import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DebeziumHeaderInterceptorTest {

    private static final String TP = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Test
    void unquotesJsonStringHeadersAndLeavesPlainOnesAlone() {
        RecordHeaders headers = new RecordHeaders();
        headers.add("traceparent", ("\"" + TP + "\"").getBytes(StandardCharsets.UTF_8));
        headers.add("eventType", "PaymentSucceeded".getBytes(StandardCharsets.UTF_8));
        headers.add("other", "\"kept\"".getBytes(StandardCharsets.UTF_8));

        DebeziumHeaderInterceptor.normalize(headers);

        assertThat(new String(headers.lastHeader("traceparent").value(), StandardCharsets.UTF_8)).isEqualTo(TP);
        assertThat(new String(headers.lastHeader("eventType").value(), StandardCharsets.UTF_8)).isEqualTo("PaymentSucceeded");
        assertThat(new String(headers.lastHeader("other").value(), StandardCharsets.UTF_8)).isEqualTo("\"kept\"");
    }

    @Test
    void outboxTraceparentWinsOverOneAddedByProducerInstrumentation() {
        RecordHeaders headers = new RecordHeaders();
        headers.add("traceparent", ("\"" + TP + "\"").getBytes(StandardCharsets.UTF_8));
        headers.add("traceparent", "00-1880ce3ad6cc0628c0d05c4c56a109dc-04e315a7f518cdb3-03".getBytes(StandardCharsets.UTF_8));

        DebeziumHeaderInterceptor.normalize(headers);

        assertThat(headers.headers("traceparent")).hasSize(1);
        assertThat(new String(headers.lastHeader("traceparent").value(), StandardCharsets.UTF_8)).isEqualTo(TP);
    }

    @Test
    void ignoresValuesThatAreNotSimpleJsonStrings() {
        assertThat(DebeziumHeaderInterceptor.unquote("\"a\\\"b\"")).isNull();
        assertThat(DebeziumHeaderInterceptor.unquote("\"")).isNull();
        assertThat(DebeziumHeaderInterceptor.unquote("plain")).isNull();
        assertThat(DebeziumHeaderInterceptor.unquote("\"\"")).isEmpty();
    }
}
