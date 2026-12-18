package com.paymesh.routing;

/** The router modes, stored as-is in {@code payments.routing_strategy}. */
public enum RoutingMode {
    /** Fixed priority list (Milestone 1). */
    STATIC,
    /** Textbook Thompson Sampling on the un-decayed, non-contextual posterior: the benchmark baseline. */
    VANILLA_TS,
    /** Hierarchical discounted contextual Thompson Sampling with breakers, exploration floor and utility. */
    DISCOUNTED_CTX_TS
}
