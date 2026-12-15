package com.jyoka.modelmesh.ratelimit;

import java.util.function.LongSupplier;

/**
 * Token bucket: holds up to {@code capacity} tokens and gains
 * {@code refillPerSecond} tokens per second. Each request takes one token,
 * so a client can burst up to the capacity and then sustain the refill rate.
 * Tokens are added lazily when the bucket is used, so no background thread is needed.
 */
public class TokenBucket {
    private final double capacity;
    private final double refillPerNano;
    private final LongSupplier nanoClock;

    private double tokens;
    private long lastRefill;

    public TokenBucket(double capacity, double refillPerSecond, LongSupplier nanoClock) {
        this.capacity = capacity;
        this.refillPerNano = refillPerSecond / 1_000_000_000.0;
        this.nanoClock = nanoClock;
        this.tokens = capacity;
        this.lastRefill = nanoClock.getAsLong();
    }

    public synchronized boolean tryAcquire() {
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    /** Milliseconds until one token is available (0 if one is available now). */
    public synchronized long retryAfterMs() {
        refill();
        if (tokens >= 1.0) {
            return 0;
        }
        if (refillPerNano <= 0) {
            return Long.MAX_VALUE;
        }
        return (long) Math.ceil((1.0 - tokens) / refillPerNano / 1_000_000.0);
    }

    private void refill() {
        long now = nanoClock.getAsLong();
        tokens = Math.min(capacity, tokens + (now - lastRefill) * refillPerNano);
        lastRefill = now;
    }
}
