package com.paymesh.core;

/** Same (merchant, Idempotency-Key) reused with a different payload. */
public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
