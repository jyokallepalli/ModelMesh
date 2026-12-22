package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TenantCostMetricsTest {

    @Test
    void costAddsUpPerTenantToTheMillionthOfADollar() {
        Metrics metrics = new Metrics();

        metrics.tenantCost("acme", 0.0000015);
        metrics.tenantCost("acme", 0.000002);
        metrics.tenantCost("ops", 0.5);

        assertThat(metrics.costByTenant().get("acme")).isEqualTo(0.000004);
        assertThat(metrics.costByTenant().get("ops")).isEqualTo(0.5);
    }

    @Test
    void zeroAndNegativeCostIsIgnored() {
        Metrics metrics = new Metrics();

        metrics.tenantCost("acme", 0.0);
        metrics.tenantCost("acme", -3.0);

        assertThat(metrics.costByTenant()).isEmpty();
        StringBuilder out = new StringBuilder();
        metrics.writePrometheus(out);
        assertThat(out.toString()).doesNotContain("mesh_tenant_cost_usd_total");
    }

    @Test
    void prometheusExportsTheCostWithATenantLabel() {
        Metrics metrics = new Metrics();
        metrics.tenantCost("acme", 0.25);
        StringBuilder out = new StringBuilder();

        metrics.writePrometheus(out);

        assertThat(out.toString()).contains("# TYPE mesh_tenant_cost_usd_total counter");
        assertThat(out.toString()).contains("mesh_tenant_cost_usd_total{tenant=\"acme\"} 0.25");
    }

    @Test
    void resetClearsIt() {
        Metrics metrics = new Metrics();
        metrics.tenantCost("acme", 1.0);

        metrics.reset();

        assertThat(metrics.costByTenant()).isEmpty();
    }
}
