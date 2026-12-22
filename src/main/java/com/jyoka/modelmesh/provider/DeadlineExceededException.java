package com.jyoka.modelmesh.provider;

/**
 * The time the client allowed for the whole request ran out. It is a kind of timeout (HTTP 504), but
 * it is the client's budget that ended, not a provider fault, so it never counts against a circuit breaker.
 */
public class DeadlineExceededException extends ProviderTimeoutException {
    public DeadlineExceededException(String message) {
        super(message);
    }
}
