package com.paymesh.api;

import java.util.LinkedHashMap;
import java.util.Map;

import com.paymesh.psp.PspId;
import com.paymesh.resilience.PspCircuitBreakers;
import com.paymesh.routing.RoutingMode;
import com.paymesh.routing.RoutingStrategyHolder;
import com.paymesh.routing.bandit.BanditStore;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator endpoints for benchmarks and demos. Like the rest of the dev API they are unauthenticated;
 * put them behind your gateway's auth before exposing the service.
 */
@RestController
@RequestMapping("/v1/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private final RoutingStrategyHolder holder;
    private final BanditStore bandit;
    private final PspCircuitBreakers breakers;

    public AdminController(RoutingStrategyHolder holder, BanditStore bandit, PspCircuitBreakers breakers) {
        this.holder = holder;
        this.bandit = bandit;
        this.breakers = breakers;
    }

    public record StrategyRequest(String strategy) {
    }

    @GetMapping("/routing-strategy")
    public Map<String, Object> strategy() {
        return Map.of("strategy", holder.current().name(), "default", holder.defaultMode().name(),
                "available", RoutingMode.values());
    }

    @PutMapping("/routing-strategy")
    public ResponseEntity<?> setStrategy(@RequestBody StrategyRequest request) {
        RoutingMode mode;
        try {
            mode = RoutingMode.valueOf(request.strategy() == null ? "" : request.strategy().trim());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_strategy",
                    "strategy must be one of STATIC, VANILLA_TS, DISCOUNTED_CTX_TS"));
        }
        RoutingMode previous = holder.current();
        holder.set(mode);
        log.info("routing strategy {} -> {}", previous, mode);
        return ResponseEntity.ok(Map.of("strategy", mode.name(), "previous", previous.name()));
    }

    @GetMapping("/bandit-state")
    public Map<String, Object> banditState() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy", holder.current().name());
        out.put("breakers", breakerState());
        out.put("keys", bandit.snapshot());
        return out;
    }

    /** Deletes all {@code bandit:*} keys and resets every breaker to CLOSED with empty windows. */
    @PostMapping("/reset-routing-state")
    public Map<String, Object> reset() {
        long deleted = bandit.reset();
        breakers.resetAll();
        log.info("routing state reset: {} bandit keys deleted, breakers closed", deleted);
        return Map.of("deletedKeys", deleted, "breakers", breakerState());
    }

    private Map<String, Object> breakerState() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (PspId psp : PspId.values()) {
            CircuitBreaker b = breakers.breaker(psp);
            CircuitBreaker.Metrics m = b.getMetrics();
            out.put(psp.name(), Map.of(
                    "state", b.getState().name(),
                    "failureRate", m.getFailureRate(),
                    "slowCallRate", m.getSlowCallRate(),
                    "bufferedCalls", m.getNumberOfBufferedCalls(),
                    "failedCalls", m.getNumberOfFailedCalls(),
                    "slowCalls", m.getNumberOfSlowCalls()));
        }
        return out;
    }
}
