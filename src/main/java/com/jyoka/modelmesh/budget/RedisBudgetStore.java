package com.jyoka.modelmesh.budget;

import com.jyoka.modelmesh.redis.RedisClient;
import java.nio.charset.StandardCharsets;

/**
 * Spend shared by every gateway instance that uses the same Redis, one counter per tenant and window
 * ({@code mm:budget:<tenant>:<window>}). INCRBY is atomic, so two instances adding at once never lose an amount,
 * and Redis forgets the counter after the window is over.
 *
 * Redis errors are thrown to the caller (see {@link BudgetService}, which then lets the request through).
 */
public class RedisBudgetStore implements BudgetStore {
    private static final String PREFIX = "mm:budget:";

    private final RedisClient redis;

    public RedisBudgetStore(RedisClient redis) {
        this.redis = redis;
    }

    private static String key(String tenant, long window) {
        return PREFIX + tenant + ":" + window;
    }

    @Override
    public long spentMicros(String tenant, long window) {
        Object raw = redis.command("GET", key(tenant, window));
        if (raw == null) {
            return 0;
        }
        return Long.parseLong(new String((byte[]) raw, StandardCharsets.UTF_8));
    }

    @Override
    public long addMicros(String tenant, long window, long micros, long ttlMs) {
        String key = key(tenant, window);
        long total = (Long) redis.command("INCRBY", key, Long.toString(micros));
        redis.command("PEXPIRE", key, Long.toString(Math.max(1, ttlMs)));
        return total;
    }
}
