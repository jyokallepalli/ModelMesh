package com.jyoka.modelmesh.redis;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.GatewayResult;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;

/**
 * Response cache shared by every gateway instance that uses the same Redis,
 * so an answer fetched by one instance is a hit on the others. Entries expire
 * after the TTL (Redis does that); eviction when memory is full is Redis's
 * job (configure maxmemory-policy). The cache is best effort: if Redis cannot
 * be reached, a read counts as a miss and a write is skipped, so requests
 * still succeed, only slower. Such errors are counted in {@link #errors()}.
 *
 * Stored value: provider, attempts, failovers, then the text, one per line;
 * only the first three newlines separate fields, the text may contain more.
 */
public class RedisResponseCache extends ResponseCache {
    private static final String PREFIX = "mm:cache:";

    private final RedisClient redis;
    private final long ttlMs;
    private final LongAdder errors = new LongAdder();

    public RedisResponseCache(RedisClient redis, long ttlMs) {
        super(1, ttlMs);
        this.redis = redis;
        this.ttlMs = ttlMs;
    }

    @Override
    public Optional<GatewayResult> get(String key) {
        try {
            byte[] data = (byte[]) redis.command("GET", PREFIX + key);
            return data == null ? Optional.empty() : Optional.ofNullable(decode(new String(data, StandardCharsets.UTF_8)));
        } catch (RuntimeException e) {
            errors.increment();
            return Optional.empty();
        }
    }

    @Override
    public void put(String key, GatewayResult result) {
        try {
            redis.command("SET", PREFIX + key, encode(result), "PX", Long.toString(Math.max(1, ttlMs)));
        } catch (RuntimeException e) {
            errors.increment();
        }
    }

    /** Number of cache entries in this Redis database (assumes it is dedicated to the gateway). */
    @Override
    public int size() {
        try {
            Object count = redis.command("DBSIZE");
            return count instanceof Long n ? (int) Math.min(Integer.MAX_VALUE, n) : 0;
        } catch (RuntimeException e) {
            errors.increment();
            return 0;
        }
    }

    public long errors() {
        return errors.sum();
    }

    static String encode(GatewayResult r) {
        return r.provider() + "\n" + r.attempts() + "\n" + r.failovers() + "\n" + r.text();
    }

    static GatewayResult decode(String value) {
        String[] parts = value.split("\n", 4);
        if (parts.length != 4) {
            return null;
        }
        try {
            return new GatewayResult(parts[3], parts[0], Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
