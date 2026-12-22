package com.jyoka.modelmesh.idempotency;

/** The idempotency key was used before with a different request. A key names one request, never two. */
public class IdempotencyMismatchException extends RuntimeException {
    public IdempotencyMismatchException() {
        super("this Idempotency-Key was already used with a different request; use a new key for a new request");
    }
}
