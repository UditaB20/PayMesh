package com.paymesh.routing;

/** What the router may use to pick a PSP. Milestone 3 bandits key on (cardBin, currency). */
public record RoutingContext(String cardBin, String currency, long amountMinor) {
}
