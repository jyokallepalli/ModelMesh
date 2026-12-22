package com.jyoka.modelmesh.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.jyoka.modelmesh.redis.RedisClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The budget store contract against a real Redis on localhost:6379. Skipped when there is none (CI starts one). */
class RedisBudgetStoreIntegrationTest extends BudgetStoreContract {

    private RedisClient redis;
    private RedisBudgetStore store;

    @BeforeEach
    void connect() {
        redis = new RedisClient("localhost", 6379, 300, 1000, 8);
        boolean up;
        try {
            up = redis.ping();
        } catch (RuntimeException e) {
            up = false;
        }
        assumeTrue(up, "no Redis on localhost:6379, skipping");
        store = new RedisBudgetStore(redis);
    }

    @AfterEach
    void cleanUp() {
        if (redis != null) {
            try {
                redis.command("EVAL", "for _, k in ipairs(redis.call('KEYS', ARGV[1])) do redis.call('DEL', k) end", "0",
                        "mm:budget:" + tenant + "*");
            } catch (RuntimeException ignored) {
                // best effort
            }
            redis.close();
        }
    }

    @Override
    BudgetStore store() {
        return store;
    }

    @Test
    void theCounterExpiresSoRedisForgetsOldWindows() {
        store.addMicros(tenant, window, 5, 45_000);

        long ttlMs = (Long) redis.command("PTTL", "mm:budget:" + tenant + ":" + window);

        assertThat(ttlMs).isBetween(1L, 45_000L);
    }
}
