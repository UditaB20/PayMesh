package com.paymesh.resilience;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Per-PSP Resilience4j circuit breaker settings (one breaker per PSP, same settings for each).
 *
 * @param slidingWindowType            COUNT_BASED (last N calls) or TIME_BASED (last N seconds)
 * @param slidingWindowSize            N calls, or N seconds for TIME_BASED
 * @param minimumNumberOfCalls         calls needed before the failure and slow-call rates are evaluated
 * @param failureRateThreshold         percentage of failed calls (retryable failures and timeouts) that opens the breaker
 * @param slowCallDurationThreshold    a call at least this slow counts as slow, even when it succeeds
 * @param slowCallRateThreshold        percentage of slow calls that opens the breaker. 80% (not 50%) so a
 *                                     brownout limited to one card BIN is left to the bandit (ADR 003)
 * @param waitDurationInOpenState      how long an OPEN breaker rejects traffic before going HALF_OPEN
 * @param permittedCallsInHalfOpenState probe calls allowed while HALF_OPEN
 */
@ConfigurationProperties("paymesh.breakers")
public record CircuitBreakerProperties(
        @DefaultValue("COUNT_BASED") io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType slidingWindowType,
        @DefaultValue("20") int slidingWindowSize,
        @DefaultValue("10") int minimumNumberOfCalls,
        @DefaultValue("50") float failureRateThreshold,
        @DefaultValue("1500ms") Duration slowCallDurationThreshold,
        @DefaultValue("80") float slowCallRateThreshold,
        @DefaultValue("10s") Duration waitDurationInOpenState,
        @DefaultValue("5") int permittedCallsInHalfOpenState) {
}
