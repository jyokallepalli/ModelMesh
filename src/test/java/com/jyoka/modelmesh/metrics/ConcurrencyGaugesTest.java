package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConcurrencyGaugesTest {

    private static String export(Metrics metrics) {
        StringBuilder out = new StringBuilder();
        metrics.writePrometheus(out);
        return out.toString();
    }

    @Test
    void inFlightAndTheAdaptiveLimitAreExportedPerProvider() {
        Metrics metrics = new Metrics();
        Map<String, double[]> source = new LinkedHashMap<>();
        source.put("mock-a", new double[] {12.5, 3});
        source.put("mock-b", new double[] {7.0, 0});
        metrics.setConcurrencySource(() -> source);

        String text = export(metrics);

        assertThat(text).contains("# TYPE mesh_provider_inflight gauge");
        assertThat(text).contains("mesh_provider_inflight{provider=\"mock-a\"} 3");
        assertThat(text).contains("# TYPE mesh_provider_concurrency_limit gauge");
        assertThat(text).contains("mesh_provider_concurrency_limit{provider=\"mock-a\"} 12.5");
        assertThat(text).contains("mesh_provider_concurrency_limit{provider=\"mock-b\"} 7");
    }

    @Test
    void withAdaptiveLimitsOffOnlyInFlightIsExported() {
        Metrics metrics = new Metrics();
        metrics.setConcurrencySource(() -> Map.of("mock-a", new double[] {-1, 2}));

        String text = export(metrics);

        assertThat(text).contains("mesh_provider_inflight{provider=\"mock-a\"} 2");
        assertThat(text).doesNotContain("mesh_provider_concurrency_limit");
    }

    @Test
    void noSourceMeansNoGauges() {
        assertThat(export(new Metrics())).doesNotContain("mesh_provider_inflight");
    }

    @Test
    void theSheddingOutcomeIsDocumentedInTheHelpText() {
        assertThat(export(new Metrics())).contains("busy, shed, deadline");
    }
}
