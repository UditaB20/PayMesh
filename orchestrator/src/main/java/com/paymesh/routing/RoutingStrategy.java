package com.paymesh.routing;

import java.util.Optional;
import java.util.Set;

import com.paymesh.psp.PspId;

/**
 * Picks the PSP for the next attempt. Implementations must be side-effect free on the request path
 * and must never return a PSP in {@code excluded} (PSPs already tried for this payment).
 */
public interface RoutingStrategy {

    /** Value stored in {@code payments.routing_strategy}: STATIC | VANILLA_TS | DISCOUNTED_CTX_TS. */
    String name();

    Optional<PspId> select(RoutingContext context, Set<PspId> excluded);
}
