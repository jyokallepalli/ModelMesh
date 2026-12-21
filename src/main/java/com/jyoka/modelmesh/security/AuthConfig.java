package com.jyoka.modelmesh.security;

import com.jyoka.modelmesh.metrics.Metrics;
import java.util.LinkedHashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * Authentication is OFF by default, so the demos and the load test work with no
 * keys. Turn it on with mesh.auth.enabled=true and give it keys in
 * mesh.auth.keys (tenant:role:sha256hex, comma separated). Enabled with no keys
 * is refused at startup, so a mistake cannot leave the gateway quietly open.
 */
@Configuration
public class AuthConfig {
    private static final Logger log = LoggerFactory.getLogger(AuthConfig.class);

    @Bean
    public ApiKeyStore apiKeyStore(@Value("${mesh.auth.keys:}") String keys) {
        return ApiKeyStore.parse(keys);
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 10)
    public ApiKeyAuthFilter apiKeyAuthFilter(ApiKeyStore store, Metrics metrics,
                                             @Value("${mesh.auth.enabled:false}") boolean enabled,
                                             @Value("${mesh.auth.public-paths:/metrics}") String publicPaths) {
        return create(enabled, store, parsePaths(publicPaths), metrics);
    }

    static ApiKeyAuthFilter create(boolean enabled, ApiKeyStore store, Set<String> publicPaths, Metrics metrics) {
        if (!enabled) {
            log.warn("API key authentication is OFF: every endpoint, including /admin, is open. "
                    + "Set mesh.auth.enabled=true for anything but a local demo.");
        } else if (store.isEmpty()) {
            throw new IllegalStateException(
                    "mesh.auth.enabled=true but mesh.auth.keys is empty. Add at least one key "
                            + "(tenant:role:sha256hex) or turn authentication off.");
        } else {
            log.info("API key authentication is ON: {} keys for tenants {}; public paths {}",
                    store.size(), store.tenants(), publicPaths);
        }
        return new ApiKeyAuthFilter(enabled, new AuthPolicy(store, publicPaths), metrics);
    }

    static Set<String> parsePaths(String csv) {
        Set<String> paths = new LinkedHashSet<>();
        if (csv != null) {
            for (String raw : csv.split(",")) {
                String path = raw.trim();
                if (path.isEmpty()) {
                    continue;
                }
                if (!path.startsWith("/")) {
                    throw new IllegalArgumentException("mesh.auth.public-paths entries must start with '/'");
                }
                paths.add(path);
            }
        }
        return paths;
    }
}
