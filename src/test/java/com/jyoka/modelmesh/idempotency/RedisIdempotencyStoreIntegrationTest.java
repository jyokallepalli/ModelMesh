package com.jyoka.modelmesh.idempotency;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.jyoka.modelmesh.redis.RedisClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** The same contract against a real Redis on localhost:6379. Skipped when there is none (CI starts one). */
class RedisIdempotencyStoreIntegrationTest extends IdempotencyStoreContract {

    private RedisClient redis;
    private RedisIdempotencyStore store;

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
        store = new RedisIdempotencyStore(redis);
    }

    @AfterEach
    void close() {
        redis.close();
    }

    @Override
    IdempotencyStore store() {
        return store;
    }

    @Override
    void advance(long ms) {
        try {
            Thread.sleep(ms + 50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
