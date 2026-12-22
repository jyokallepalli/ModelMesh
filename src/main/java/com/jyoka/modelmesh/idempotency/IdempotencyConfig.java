package com.jyoka.modelmesh.idempotency;

import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.redis.RedisClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Idempotency keys are remembered in memory, or in Redis when mesh.redis.enabled=true (shared by all instances).
 */
@Configuration
public class IdempotencyConfig {

    @Bean
    public IdempotencyService idempotencyService(RedisClient redis, Metrics metrics,
            @Value("${mesh.redis.enabled:false}") boolean redisEnabled,
            @Value("${mesh.idempotency.ttl-seconds:86400}") long ttlSeconds,
            @Value("${mesh.idempotency.in-progress-seconds:60}") long inProgressSeconds,
            @Value("${mesh.idempotency.max-entries:10000}") int maxEntries) {
        IdempotencyStore store = redisEnabled ? new RedisIdempotencyStore(redis)
                : new InMemoryIdempotencyStore(maxEntries);
        return new IdempotencyService(store, Math.max(1, ttlSeconds) * 1000, Math.max(1, inProgressSeconds) * 1000,
                metrics);
    }
}
