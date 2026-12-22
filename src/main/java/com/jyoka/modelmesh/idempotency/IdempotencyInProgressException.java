package com.jyoka.modelmesh.idempotency;

/** The same idempotency key is being processed right now. The client should wait a moment and send it again. */
public class IdempotencyInProgressException extends RuntimeException {
    public IdempotencyInProgressException() {
        super("a request with this Idempotency-Key is still being processed; retry in a moment");
    }
}
