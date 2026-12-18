package com.paymesh.routing;

/** Why the router picked a PSP; the {@code reason} label of {@code paymesh_router_selections_total}. */
public enum SelectionReason {
    BANDIT, EXPLORE, STATIC, FALLBACK;

    public String label() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
