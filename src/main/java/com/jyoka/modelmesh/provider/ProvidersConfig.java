package com.jyoka.modelmesh.provider;

import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Two mock providers with different speed, price and abilities, so the router has a real choice:
 * A is faster and costs more, and is the one that "reasons"; B is slower and cheaper, and takes
 * longer prompts. The prices are made up (the mocks cost nothing), but they behave like real ones
 * in cost-aware routing and cost figures.
 *
 * Each provider also takes policy settings, for example for A:
 *   mesh.providers.a.capabilities=chat,fast,reasoning
 *   mesh.providers.a.max-input-tokens=4000     (0 = no limit)
 *   mesh.providers.a.input-usd-per-mtok=3.0    mesh.providers.a.output-usd-per-mtok=15.0
 *   mesh.providers.a.priority=0                (lower is tried first)
 *   mesh.providers.a.tenants=acme,ops          (empty = every tenant)
 *   mesh.providers.a.max-concurrent=0          (0 = no limit)
 */
@Configuration
public class ProvidersConfig {

    @Bean
    public Provider mockA(Environment env,
                          @Value("${mesh.providers.a.name:mock-a}") String name,
                          @Value("${mesh.providers.a.latency-ms:50}") long latencyMs,
                          @Value("${mesh.providers.a.failure-rate:0.0}") double failureRate,
                          @Value("${mesh.providers.a.cost:1.0}") double cost) {
        MockProvider provider = new MockProvider(name, latencyMs, failureRate, cost);
        provider.setProfile(profile(env, "mesh.providers.a.", "chat,fast,reasoning", 4000, 3.0, 15.0));
        return provider;
    }

    @Bean
    public Provider mockB(Environment env,
                          @Value("${mesh.providers.b.name:mock-b}") String name,
                          @Value("${mesh.providers.b.latency-ms:120}") long latencyMs,
                          @Value("${mesh.providers.b.failure-rate:0.0}") double failureRate,
                          @Value("${mesh.providers.b.cost:0.5}") double cost) {
        MockProvider provider = new MockProvider(name, latencyMs, failureRate, cost);
        provider.setProfile(profile(env, "mesh.providers.b.", "chat,cheap,long-context", 0, 0.5, 2.5));
        return provider;
    }

    /** Reads the policy settings under a prefix such as "mesh.providers.a.", with these defaults. */
    public static ProviderProfile profile(Environment env, String prefix, String defaultCapabilities,
                                          int defaultMaxInput, double defaultIn, double defaultOut) {
        return new ProviderProfile(
                ProviderProfile.parseSet(env.getProperty(prefix + "capabilities", defaultCapabilities)),
                env.getProperty(prefix + "max-input-tokens", Integer.class, defaultMaxInput),
                env.getProperty(prefix + "input-usd-per-mtok", Double.class, defaultIn),
                env.getProperty(prefix + "output-usd-per-mtok", Double.class, defaultOut),
                env.getProperty(prefix + "priority", Integer.class, 0),
                tenants(env.getProperty(prefix + "tenants", "")),
                env.getProperty(prefix + "max-concurrent", Integer.class, 0));
    }

    private static Set<String> tenants(String csv) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String t : csv.split(",")) {
            if (!t.isBlank()) {
                out.add(t.trim());
            }
        }
        return out;
    }
}
