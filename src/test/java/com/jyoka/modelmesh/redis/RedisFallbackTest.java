package com.jyoka.modelmesh.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.gateway.GatewayResult;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import org.junit.jupiter.api.Test;

/** What happens when Redis is not there. Port 1 is never a Redis. */
class RedisFallbackTest {

    private final RedisClient dead = new RedisClient("localhost", 1, 100, 100, 2);

    @Test
    void theLimiterFallsBackToInMemoryLimits() {
        RedisRateLimiter limiter = new RedisRateLimiter(dead, 2, 0.001);

        limiter.check("c");
        limiter.check("c");
        assertThatThrownBy(() -> limiter.check("c")).isInstanceOf(RateLimitExceededException.class);

        assertThat(limiter.fallbacks()).isEqualTo(3);
    }

    @Test
    void theCacheMissesAndDoesNotThrow() {
        RedisResponseCache cache = new RedisResponseCache(dead, 1000);

        cache.put("k", new GatewayResult("t", "p", 1, 0));

        assertThat(cache.get("k")).isEmpty();
        assertThat(cache.size()).isZero();
        assertThat(cache.errors()).isEqualTo(3);
    }

    @Test
    void cachedValuesSurviveEncodingWithNewlinesAndUnicode() {
        GatewayResult original = new GatewayResult("line1\nline2: ünï", "mock-b", 2, 1);

        GatewayResult decoded = RedisResponseCache.decode(RedisResponseCache.encode(original));

        assertThat(decoded).isEqualTo(original);
    }

    @Test
    void aCorruptCachedValueDecodesToNull() {
        assertThat(RedisResponseCache.decode("garbage")).isNull();
        assertThat(RedisResponseCache.decode("p\nx\ny\ntext")).isNull();
    }
}
