package com.paymesh.routing;

import com.paymesh.psp.PspId;

/**
 * A routing decision: the PSP, the mode that made it, and why. {@code holdsPermit} is true when the PSP's
 * breaker is HALF_OPEN and this selection took one of its probe permits; the caller must either record the
 * call's outcome or release the permit.
 */
public record Selection(PspId psp, RoutingMode mode, SelectionReason reason, boolean holdsPermit) {

    public Selection(PspId psp, RoutingMode mode, SelectionReason reason) {
        this(psp, mode, reason, false);
    }
}
