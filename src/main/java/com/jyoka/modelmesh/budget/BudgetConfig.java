package com.jyoka.modelmesh.budget;

import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.redis.RedisClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Per-tenant spend limits, off by default (mesh.budget.enabled=true). They need authentication, because the
 * tenant is the authenticated caller. Spend is kept in Redis when mesh.redis.enabled=true, so all instances share it.
 */
@Configuration
public class BudgetConfig {

    @Bean
    public BudgetService budgetService(RedisClient redis, Metrics metrics,
            @Value("${mesh.budget.enabled:false}") boolean enabled,
            @Value("${mesh.redis.enabled:false}") boolean redisEnabled,
            @Value("${mesh.budget.window-seconds:86400}") long windowSeconds,
            @Value("${mesh.budget.default-usd:0}") double defaultUsd,
            @Value("${mesh.budget.tenants:}") String tenants) {
        if (!enabled) {
            return BudgetService.disabled();
        }
        BudgetStore store = redisEnabled ? new RedisBudgetStore(redis) : new InMemoryBudgetStore();
        return new BudgetService(store, windowSeconds, defaultUsd, BudgetService.parseLimits(tenants), metrics,
                System::currentTimeMillis);
    }
}
