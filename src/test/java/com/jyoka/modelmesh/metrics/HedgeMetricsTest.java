package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class HedgeMetricsTest {

    @Test
    void countsAndExportsHedges() {
        Metrics metrics = new Metrics();
        metrics.hedgeFired();
        metrics.hedgeFired();
        metrics.hedgeWon();

        StringBuilder out = new StringBuilder();
        metrics.writePrometheus(out);

        assertThat(metrics.hedgesFired()).isEqualTo(2);
        assertThat(metrics.hedgesWon()).isEqualTo(1);
        assertThat(out.toString())
                .contains("mesh_hedges_fired_total 2")
                .contains("mesh_hedges_won_total 1");
    }

    @Test
    void resetClearsHedges() {
        Metrics metrics = new Metrics();
        metrics.hedgeFired();

        metrics.reset();

        assertThat(metrics.hedgesFired()).isZero();
    }
}
