package com.jyoka.modelmesh.config;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.redis.RedisClient;
import com.jyoka.modelmesh.redis.RedisRateLimiter;
import com.jyoka.modelmesh.redis.RedisResponseCache;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The rate limiter and cache live in memory by default (one gateway instance).
 * With mesh.redis.enabled=true they live in Redis instead, so several gateway
 * instances share one limit and one cache.
 */
@Configuration
public class GatewayBeans {

    @Bean(destroyMethod = "close")
    public RedisClient redisClient(@Value("${mesh.redis.host:localhost}") String host,
                                   @Value("${mesh.redis.port:6379}") int port) {
        return new RedisClient(host, port); // connects lazily, so it is harmless when Redis is off
    }

    @Bean
    public RateLimiter rateLimiter(RedisClient redis,
                                   @Value("${mesh.redis.enabled:false}") boolean redisEnabled,
                                   @Value("${mesh.ratelimit.capacity:10}") double capacity,
                                   @Value("${mesh.ratelimit.refill-per-second:5}") double refillPerSecond) {
        return redisEnabled
                ? new RedisRateLimiter(redis, capacity, refillPerSecond)
                : new RateLimiter(capacity, refillPerSecond);
    }

    @Bean
    public ResponseCache responseCache(RedisClient redis,
                                       @Value("${mesh.redis.enabled:false}") boolean redisEnabled,
                                       @Value("${mesh.cache.max-entries:1000}") int maxEntries,
                                       @Value("${mesh.cache.ttl-seconds:300}") long ttlSeconds) {
        return redisEnabled
                ? new RedisResponseCache(redis, ttlSeconds * 1000)
                : new ResponseCache(maxEntries, ttlSeconds * 1000);
    }
}
