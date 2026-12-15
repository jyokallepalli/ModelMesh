package com.jyoka.modelmesh.ratelimit;

public class RateLimitExceededException extends RuntimeException {
    private final long retryAfterMs;

    public RateLimitExceededException(String clientId, long retryAfterMs) {
        super("rate limit exceeded for client '" + clientId + "', retry in " + retryAfterMs + " ms");
        this.retryAfterMs = retryAfterMs;
    }

    public long retryAfterMs() {
        return retryAfterMs;
    }
}
