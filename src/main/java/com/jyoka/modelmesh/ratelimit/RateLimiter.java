package com.jyoka.modelmesh.ratelimit;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * One token bucket per client id. Requests without a client id share the
 * "anonymous" bucket. The state is in memory, so limits apply per gateway
 * instance, and buckets are never evicted (fine for a fixed set of clients).
 */
public class RateLimiter {
    static final String ANONYMOUS = "anonymous";

    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final double capacity;
    private final double refillPerSecond;
    private final LongSupplier nanoClock;

    public RateLimiter(double capacity, double refillPerSecond) {
        this(capacity, refillPerSecond, System::nanoTime);
    }

    public RateLimiter(double capacity, double refillPerSecond, LongSupplier nanoClock) {
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.nanoClock = nanoClock;
    }

    /** Takes one token for the client, or throws if the client is over its limit. */
    public void check(String clientId) {
        String id = (clientId == null || clientId.isBlank()) ? ANONYMOUS : clientId;
        TokenBucket bucket = buckets.computeIfAbsent(id,
                key -> new TokenBucket(capacity, refillPerSecond, nanoClock));
        if (!bucket.tryAcquire()) {
            throw new RateLimitExceededException(id, bucket.retryAfterMs());
        }
    }
}
