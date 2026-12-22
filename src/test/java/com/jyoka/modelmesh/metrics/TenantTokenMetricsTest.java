package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TenantTokenMetricsTest {

    @Test
    void addsUpTokensPerTenant() {
        Metrics metrics = new Metrics();

        metrics.tenantTokens("acme", 10, 20);
        metrics.tenantTokens("acme", 5, 5);
        metrics.tenantTokens("globex", 1, 2);

        assertThat(metrics.tokensByTenant().get("acme").get("inputTokens")).isEqualTo(15L);
        assertThat(metrics.tokensByTenant().get("acme").get("outputTokens")).isEqualTo(25L);
        assertThat(metrics.tokensByTenant().get("globex").get("outputTokens")).isEqualTo(2L);
    }

    @Test
    void showsUpInPrometheusText() {
        Metrics metrics = new Metrics();
        metrics.tenantTokens("acme", 10, 20);
        StringBuilder out = new StringBuilder();

        metrics.writePrometheus(out);

        assertThat(out.toString())
                .contains("# TYPE mesh_tenant_tokens_total counter")
                .contains("mesh_tenant_tokens_total{tenant=\"acme\",direction=\"input\"} 10")
                .contains("mesh_tenant_tokens_total{tenant=\"acme\",direction=\"output\"} 20");
    }

    @Test
    void thereAreNoTenantTokenLinesUntilSomethingIsRecordedAndResetClearsThem() {
        Metrics metrics = new Metrics();
        StringBuilder before = new StringBuilder();
        metrics.writePrometheus(before);
        assertThat(before.toString()).doesNotContain("mesh_tenant_tokens_total");

        metrics.tenantTokens("acme", 1, 1);
        metrics.reset();

        assertThat(metrics.tokensByTenant()).isEmpty();
    }

    @Test
    void negativeNumbersAreIgnored() {
        Metrics metrics = new Metrics();

        metrics.tenantTokens("acme", -5, -5);

        assertThat(metrics.tokensByTenant().get("acme").get("inputTokens")).isEqualTo(0L);
    }
}
