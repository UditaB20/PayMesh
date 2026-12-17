package com.paymesh.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class AttemptRankTest {

    @Test
    void ranksFollowTheSpecifiedOrder() {
        assertThat(AttemptRank.of(AttemptStatus.CREATED)).isEqualTo(1);
        assertThat(AttemptRank.of(AttemptStatus.IN_FLIGHT)).isEqualTo(2);
        assertThat(AttemptRank.of(AttemptStatus.ATTEMPT_UNKNOWN)).isEqualTo(2);
        assertThat(AttemptRank.of(AttemptStatus.AUTHORIZED)).isEqualTo(3);
        assertThat(AttemptRank.of(AttemptStatus.SUCCEEDED)).isEqualTo(4);
        assertThat(AttemptRank.of(AttemptStatus.HARD_DECLINED)).isEqualTo(4);
        assertThat(AttemptRank.of(AttemptStatus.FAILED_RETRYABLE)).isEqualTo(4);
        assertThat(AttemptRank.of(AttemptStatus.VOIDED)).isEqualTo(5);
        assertThat(AttemptRank.of(AttemptStatus.REFUNDED)).isEqualTo(5);
    }

    @ParameterizedTest(name = "{0} -> {1} allowed={2}")
    @CsvSource({
            "IN_FLIGHT, AUTHORIZED, true",
            "IN_FLIGHT, SUCCEEDED, true",
            "AUTHORIZED, SUCCEEDED, true",
            "SUCCEEDED, AUTHORIZED, false",       // the classic out-of-order regression
            "SUCCEEDED, SUCCEEDED, false",        // duplicate
            "SUCCEEDED, FAILED_RETRYABLE, false", // a stale failure never undoes a capture
            "FAILED_RETRYABLE, SUCCEEDED, true",  // capture evidence beats a negative classification
            "HARD_DECLINED, SUCCEEDED, true",
            "ATTEMPT_UNKNOWN, AUTHORIZED, false", // stays in the reconciler's queue until captured/failed
            "ATTEMPT_UNKNOWN, SUCCEEDED, true",
            "ATTEMPT_UNKNOWN, FAILED_RETRYABLE, true",
            "SUCCEEDED, REFUNDED, true",
            "REFUNDED, SUCCEEDED, false",         // a late capture notice after the refund
            "REFUNDED, AUTHORIZED, false"
    })
    void transitions(AttemptStatus from, AttemptStatus to, boolean allowed) {
        assertThat(AttemptRank.canTransition(from, to)).isEqualTo(allowed);
    }

    @ParameterizedTest
    @EnumSource(AttemptStatus.class)
    void nothingLeavesRank5(AttemptStatus to) {
        assertThat(AttemptRank.canTransition(AttemptStatus.REFUNDED, to)).isFalse();
        assertThat(AttemptRank.canTransition(AttemptStatus.VOIDED, to)).isFalse();
    }
}
