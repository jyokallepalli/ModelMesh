package com.jyoka.modelmesh.provider;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Two mock providers with different speed and price: A is faster but
 * costs more, B is slower but cheaper. That gives the router a real choice.
 */
@Configuration
public class ProvidersConfig {

    @Bean
    public Provider mockA(@Value("${mesh.providers.a.name:mock-a}") String name,
                          @Value("${mesh.providers.a.latency-ms:50}") long latencyMs,
                          @Value("${mesh.providers.a.failure-rate:0.0}") double failureRate,
                          @Value("${mesh.providers.a.cost:1.0}") double cost) {
        return new MockProvider(name, latencyMs, failureRate, cost);
    }

    @Bean
    public Provider mockB(@Value("${mesh.providers.b.name:mock-b}") String name,
                          @Value("${mesh.providers.b.latency-ms:120}") long latencyMs,
                          @Value("${mesh.providers.b.failure-rate:0.0}") double failureRate,
                          @Value("${mesh.providers.b.cost:0.5}") double cost) {
        return new MockProvider(name, latencyMs, failureRate, cost);
    }
}
