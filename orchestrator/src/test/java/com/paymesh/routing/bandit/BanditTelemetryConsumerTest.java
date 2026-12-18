package com.paymesh.routing.bandit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BanditTelemetryConsumerTest {

    @Test
    void settledStatusesMapToOutcomesAndUnsettledOnesAreSkipped() {
        assertThat(BanditTelemetryConsumer.outcomeOfStatus("SUCCEEDED")).isEqualTo("SUCCEEDED");
        assertThat(BanditTelemetryConsumer.outcomeOfStatus("HARD_DECLINED")).isEqualTo("HARD_DECLINE");
        assertThat(BanditTelemetryConsumer.outcomeOfStatus("FAILED_RETRYABLE")).isEqualTo("RETRYABLE_FAILURE");
        assertThat(BanditTelemetryConsumer.outcomeOfStatus("AUTHORIZED")).isNull();
        assertThat(BanditTelemetryConsumer.outcomeOfStatus("ATTEMPT_UNKNOWN")).isNull();
        assertThat(BanditTelemetryConsumer.outcomeOfStatus("REFUNDED")).isNull();
        assertThat(BanditTelemetryConsumer.outcomeOfStatus(null)).isNull();
    }
}
