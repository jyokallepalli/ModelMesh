package com.jyoka.modelmesh.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.GatewayResult;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Runs against a real Redis on localhost:6379 (CI starts one). If none is
 * running these tests are skipped, so a plain mvnw verify still passes.
 * Every key is random, so nothing else in that Redis is touched.
 */
class RedisIntegrationTest {

    private RedisClient redis;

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
    }

    @AfterEach
    void close() {
        redis.close();
    }

    private static boolean allowed(RedisRateLimiter limiter, String id) {
        try {
            limiter.check(id);
            return true;
        } catch (RateLimitExceededException e) {
            return false;
        }
    }

    @Test
    void twoLimiterInstancesShareOneBucket() {
        String id = "it-" + UUID.randomUUID();
        RedisRateLimiter a = new RedisRateLimiter(redis, 3, 0.001);
        RedisRateLimiter b = new RedisRateLimiter(redis, 3, 0.001);

        assertThat(allowed(a, id)).isTrue();
        assertThat(allowed(b, id)).isTrue();
        assertThat(allowed(a, id)).isTrue();
        assertThat(allowed(b, id)).isFalse();
        assertThat(a.fallbacks() + b.fallbacks()).isZero();
    }

    @Test
    void theDeniedErrorSaysHowLongToWait() {
        String id = "it-" + UUID.randomUUID();
        RedisRateLimiter limiter = new RedisRateLimiter(redis, 1, 1);
        limiter.check(id);

        try {
            limiter.check(id);
        } catch (RateLimitExceededException e) {
            assertThat(e.retryAfterMs()).isBetween(1L, 1000L);
            return;
        }
        throw new AssertionError("expected the second call to be limited");
    }

    @Test
    void concurrentCallsNeverGiveOutMoreTokensThanTheBucketHolds() throws Exception {
        String id = "it-" + UUID.randomUUID();
        RedisRateLimiter limiter = new RedisRateLimiter(redis, 50, 0.0001);
        AtomicInteger granted = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            futures.add(pool.submit(() -> {
                for (int i = 0; i < 30; i++) {
                    if (allowed(limiter, id)) {
                        granted.incrementAndGet();
                    }
                }
            }));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(granted.get()).isEqualTo(50);
    }

    @Test
    void aCacheEntryWrittenByOneInstanceIsAHitOnAnother() {
        String key = ResponseCache.keyFor("it-" + UUID.randomUUID());
        RedisResponseCache one = new RedisResponseCache(redis, 5000);
        RedisResponseCache two = new RedisResponseCache(redis, 5000);

        assertThat(one.get(key)).isEmpty();
        one.put(key, new GatewayResult("hello\nworld", "mock-a", 1, 0));

        assertThat(two.get(key)).contains(new GatewayResult("hello\nworld", "mock-a", 1, 0));
        assertThat(one.errors() + two.errors()).isZero();
    }

    @Test
    void cacheEntriesExpire() throws Exception {
        String key = ResponseCache.keyFor("it-" + UUID.randomUUID());
        RedisResponseCache cache = new RedisResponseCache(redis, 150);
        cache.put(key, new GatewayResult("t", "p", 1, 0));
        assertThat(cache.get(key)).isPresent();

        Thread.sleep(300);

        assertThat(cache.get(key)).isEmpty();
    }
}
