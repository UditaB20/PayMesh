package com.paymesh.resilience;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditStore;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * One programmatic Resilience4j {@link CircuitBreaker} per PSP (no AOP, no starter). The orchestrator
 * records each classified outcome here, outside any transaction:
 * <ul>
 *   <li>SUCCEEDED: {@code onSuccess(latency)}, so slow successes still count towards the slow-call rate</li>
 *   <li>HARD_DECLINE: ignored. A card decline says nothing about the PSP's health</li>
 *   <li>RETRYABLE_FAILURE, AMBIGUOUS_TIMEOUT: {@code onError(latency)}</li>
 * </ul>
 * When a breaker closes again after HALF_OPEN probes succeed, the recovery hook softens the PSP's
 * {@code beta} in Redis so the bandit ramps traffic back instead of waiting for its stale failures to decay.
 */
@Component
public class PspCircuitBreakers {

    private static final Logger log = LoggerFactory.getLogger(PspCircuitBreakers.class);

    private final CircuitBreakerRegistry registry;
    private final Map<PspId, CircuitBreaker> breakers = new EnumMap<>(PspId.class);
    private final BanditStore bandit;
    private final MeterRegistry meters;

    public PspCircuitBreakers(CircuitBreakerProperties props, BanditStore bandit, MeterRegistry meters) {
        this.bandit = bandit;
        this.meters = meters;
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(props.slidingWindowType())
                .slidingWindowSize(props.slidingWindowSize())
                .minimumNumberOfCalls(props.minimumNumberOfCalls())
                .failureRateThreshold(props.failureRateThreshold())
                .slowCallDurationThreshold(props.slowCallDurationThreshold())
                .slowCallRateThreshold(props.slowCallRateThreshold())
                .waitDurationInOpenState(props.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(props.permittedCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        this.registry = CircuitBreakerRegistry.of(config);
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meters);
        for (PspId psp : PspId.values()) {
            CircuitBreaker breaker = registry.circuitBreaker(psp.name());
            breaker.getEventPublisher().onStateTransition(event -> {
                log.info("circuit breaker {} {}", psp, event.getStateTransition());
                if (event.getStateTransition() == CircuitBreaker.StateTransition.HALF_OPEN_TO_CLOSED) {
                    // Off the caller's (checkout) thread: the hook does a Redis round trip.
                    Thread.ofVirtual().name("breaker-recovery-" + psp).start(() -> softenRecovered(psp));
                }
            });
            breakers.put(psp, breaker);
        }
    }

    public CircuitBreaker breaker(PspId psp) {
        return breakers.get(psp);
    }

    public CircuitBreaker.State state(PspId psp) {
        return breakers.get(psp).getState();
    }

    /** Records a classified PSP call outcome. HARD_DECLINE is ignored (but frees a HALF_OPEN permit). */
    public void record(PspId psp, OutcomeCategory outcome, long latencyMs, boolean holdsPermit) {
        CircuitBreaker breaker = breakers.get(psp);
        switch (outcome) {
            case SUCCEEDED -> breaker.onSuccess(latencyMs, TimeUnit.MILLISECONDS);
            case RETRYABLE_FAILURE, AMBIGUOUS_TIMEOUT ->
                    breaker.onError(latencyMs, TimeUnit.MILLISECONDS, new PspFailureException(psp, outcome));
            case HARD_DECLINE -> {
                if (holdsPermit) {
                    breaker.releasePermission();
                }
            }
        }
    }

    /** Returns a HALF_OPEN probe permit that was acquired for a call that never happened. */
    public void release(PspId psp) {
        breakers.get(psp).releasePermission();
    }

    /** Back to CLOSED with empty windows, for clean benchmark runs. */
    public void resetAll() {
        breakers.values().forEach(CircuitBreaker::reset);
    }

    public Map<PspId, CircuitBreaker> all() {
        return Map.copyOf(breakers);
    }

    private void softenRecovered(PspId psp) {
        try {
            long softened = bandit.soften(psp);
            meters.counter("paymesh_bandit_soften_total", "psp", psp.name(), "result", "ok").increment();
            log.info("breaker recovery hook: softened beta on {} bandit keys of {}", softened, psp);
        } catch (RuntimeException e) {
            meters.counter("paymesh_bandit_soften_total", "psp", psp.name(), "result", "error").increment();
            log.warn("breaker recovery hook failed for {}", psp, e);
        }
    }
}
