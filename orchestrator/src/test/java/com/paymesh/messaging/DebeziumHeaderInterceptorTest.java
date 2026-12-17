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
    void ignoresValuesThatAreNotSimpleJsonStrings() {
        assertThat(DebeziumHeaderInterceptor.unquote("\"a\\\"b\"")).isNull();
        assertThat(DebeziumHeaderInterceptor.unquote("\"")).isNull();
        assertThat(DebeziumHeaderInterceptor.unquote("plain")).isNull();
        assertThat(DebeziumHeaderInterceptor.unquote("\"\"")).isEmpty();
    }
}
