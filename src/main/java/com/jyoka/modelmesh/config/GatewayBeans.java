package com.jyoka.modelmesh.config;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class GatewayBeans {

    @Bean
    public RateLimiter rateLimiter(@Value("${mesh.ratelimit.capacity:10}") double capacity,
                                   @Value("${mesh.ratelimit.refill-per-second:5}") double refillPerSecond) {
        return new RateLimiter(capacity, refillPerSecond);
    }

    @Bean
    public ResponseCache responseCache(@Value("${mesh.cache.max-entries:1000}") int maxEntries,
                                       @Value("${mesh.cache.ttl-seconds:300}") long ttlSeconds) {
        return new ResponseCache(maxEntries, ttlSeconds * 1000);
    }
}
