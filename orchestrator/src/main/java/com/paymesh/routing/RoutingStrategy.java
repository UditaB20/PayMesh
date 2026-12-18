package com.paymesh.routing;

import java.util.Optional;
import java.util.Set;

import com.paymesh.psp.PspId;

/**
 * One routing mode. Implementations read state but never write it on the request path (the bandit learns
 * asynchronously from {@code payment.attempt.telemetry}), and never return a PSP in {@code excluded}
 * (PSPs already tried for this payment).
 */
public interface RoutingStrategy {

    RoutingMode mode();

    Optional<Selection> select(RoutingContext context, Set<PspId> excluded);
}
