package com.paymesh.routing;

import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The live routing mode, switchable at runtime through {@code PUT /v1/admin/routing-strategy}. It is held in
 * memory: per instance, and back to {@code paymesh.routing.default-strategy} after a restart.
 */
@Component
public class RoutingStrategyHolder {

    private final RoutingMode defaultMode;
    private final AtomicReference<RoutingMode> current;

    public RoutingStrategyHolder(@Value("${paymesh.routing.default-strategy:DISCOUNTED_CTX_TS}") RoutingMode defaultMode) {
        this.defaultMode = defaultMode;
        this.current = new AtomicReference<>(defaultMode);
    }

    public RoutingMode current() {
        return current.get();
    }

    public RoutingMode defaultMode() {
        return defaultMode;
    }

    public void set(RoutingMode mode) {
        current.set(mode);
    }
}
