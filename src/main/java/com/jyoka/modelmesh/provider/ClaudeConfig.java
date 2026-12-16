package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.metrics.Metrics;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Adds a real Claude provider next to the mock ones when
 * mesh.providers.claude.enabled=true. The key is read only from the
 * ANTHROPIC_API_KEY environment variable (never put it in a file in the repo).
 */
@Configuration
@Conditional(ClaudeEnabledCondition.class)
public class ClaudeConfig {

    @Bean
    public Provider claude(Metrics metrics,
                           @Value("${ANTHROPIC_API_KEY:}") String apiKey,
                           @Value("${mesh.providers.claude.name:claude}") String name,
                           @Value("${mesh.providers.claude.base-url:https://api.anthropic.com}") String baseUrl,
                           @Value("${mesh.providers.claude.model:claude-haiku-5-5}") String model,
                           @Value("${mesh.providers.claude.max-tokens:512}") int maxTokens,
                           @Value("${mesh.providers.claude.input-usd-per-mtok:0}") double inputUsdPerMTok,
                           @Value("${mesh.providers.claude.output-usd-per-mtok:0}") double outputUsdPerMTok,
                           @Value("${mesh.providers.claude.cost:2.0}") double cost) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException(
                    "mesh.providers.claude.enabled=true but the ANTHROPIC_API_KEY environment variable is not set");
        }
        return new ClaudeProvider(name, baseUrl, apiKey, model, maxTokens,
                inputUsdPerMTok, outputUsdPerMTok, cost, metrics);
    }
}
