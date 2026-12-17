package com.paymesh.core;

/** The 4-way bucket every PSP authorize result is classified into. */
public enum OutcomeCategory {
    /** Charge captured. Terminal. */
    SUCCEEDED,
    /** Issuer said no for good (stolen card, do-not-honor...). Terminal, ZERO failover. */
    HARD_DECLINE,
    /** The PSP definitely did not charge (429, 503, connection refused, soft decline). Fail over. */
    RETRYABLE_FAILURE,
    /** The request may or may not have been charged (read timeout, 502/504, broken pipe). */
    AMBIGUOUS_TIMEOUT
}
