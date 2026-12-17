package com.paymesh.reconciliation;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ReconcilePropertiesTest {

    @Test
    void backoffIs5s15s45s120s300sThenExhausted() {
        ReconcileProperties props = new ReconcileProperties(true, Duration.ofSeconds(5), Duration.ofSeconds(2), 50,
                Duration.ofSeconds(30), List.of(Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(45),
                Duration.ofSeconds(120), Duration.ofSeconds(300)));
        assertThat(props.backoffAfter(1)).isEqualTo(Duration.ofSeconds(5));
        assertThat(props.backoffAfter(2)).isEqualTo(Duration.ofSeconds(15));
        assertThat(props.backoffAfter(3)).isEqualTo(Duration.ofSeconds(45));
        assertThat(props.backoffAfter(4)).isEqualTo(Duration.ofSeconds(120));
        assertThat(props.backoffAfter(5)).isEqualTo(Duration.ofSeconds(300));
        assertThat(props.backoffAfter(6)).as("RECONCILE_EXHAUSTED").isNull();
    }
}
