package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class UsageMetricsTest {

    @Test
    void tokensAndCostAreSummedPerProviderAndExported() {
        Metrics metrics = new Metrics();
        metrics.tokensUsed("claude", 100, 50, 1_500);
        metrics.tokensUsed("claude", 200, 25, 500);

        StringBuilder out = new StringBuilder();
        metrics.writePrometheus(out);

        assertThat(metrics.usage().get("claude").get("inputTokens")).isEqualTo(300L);
        assertThat(metrics.usage().get("claude").get("outputTokens")).isEqualTo(75L);
        assertThat(metrics.usage().get("claude").get("costUsd")).isEqualTo(0.002);
        assertThat(out.toString())
                .contains("mesh_tokens_total{provider=\"claude\",direction=\"input\"} 300")
                .contains("mesh_tokens_total{provider=\"claude\",direction=\"output\"} 75")
                .contains("mesh_cost_usd_total{provider=\"claude\"} 0.002");
    }

    @Test
    void noUsageLinesWhenNoProviderReportsUsage() {
        StringBuilder out = new StringBuilder();
        new Metrics().writePrometheus(out);

        assertThat(out.toString()).doesNotContain("mesh_tokens_total");
    }

    @Test
    void resetClearsUsage() {
        Metrics metrics = new Metrics();
        metrics.tokensUsed("claude", 1, 1, 1);

        metrics.reset();

        assertThat(metrics.usage()).isEmpty();
    }
}
