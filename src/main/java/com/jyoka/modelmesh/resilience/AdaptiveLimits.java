package com.jyoka.modelmesh.resilience;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * One {@link AdaptiveLimiter} per provider, created on first use. Off by default (mesh.adaptive.enabled=false):
 * then {@link #forProvider} returns null and the gateway behaves exactly as before.
 */
@Component
public class AdaptiveLimits {
    private final boolean enabled;
    private final AdaptiveLimiter.Config config;
    private final ConcurrentHashMap<String, AdaptiveLimiter> limiters = new ConcurrentHashMap<>();

    @Autowired
    public AdaptiveLimits(@Value("${mesh.adaptive.enabled:false}") boolean enabled,
                          @Value("${mesh.adaptive.initial-limit:20}") double initial,
                          @Value("${mesh.adaptive.min-limit:2}") double min,
                          @Value("${mesh.adaptive.max-limit:500}") double max,
                          @Value("${mesh.adaptive.tolerance:1.5}") double tolerance,
                          @Value("${mesh.adaptive.backoff:0.9}") double backoff,
                          @Value("${mesh.adaptive.window-ms:10000}") long windowMs) {
        this(enabled, new AdaptiveLimiter.Config(initial, min, max, tolerance, backoff, windowMs));
    }

    public AdaptiveLimits(boolean enabled, AdaptiveLimiter.Config config) {
        this.enabled = enabled;
        this.config = config;
    }

    public static AdaptiveLimits disabled() {
        return new AdaptiveLimits(false, AdaptiveLimiter.Config.defaults());
    }

    public boolean enabled() {
        return enabled;
    }

    /** The limiter for this provider, or null when adaptive limits are off. */
    public AdaptiveLimiter forProvider(String name) {
        if (!enabled) {
            return null;
        }
        return limiters.computeIfAbsent(name, k -> new AdaptiveLimiter(config));
    }
}
