package com.paymesh.core;

public class NoEligiblePspException extends RuntimeException {

    public NoEligiblePspException() {
        super("No eligible PSP available for this payment");
    }
}
