package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.GatewayResult;
import com.jyoka.modelmesh.metrics.LatencySummary;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.routing.Router;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MetricsControllerTest {

    private final Metrics metrics = new Metrics();
    private final CircuitBreakers breakers = new CircuitBreakers(3, 60_000);
    private final ResponseCache cache = new ResponseCache(10, 60_000);
    private final Router router = new Router(List.of(
            new MockProvider("mock-a", 0, 0.0, 1.0),
            new MockProvider("mock-b", 0, 0.0, 0.5)), "round-robin");
    private final MetricsController controller = new MetricsController(metrics, breakers, cache, router);

    @Test
    void prometheusOutputIncludesGauges() {
        cache.put("k", new GatewayResult("x", "mock-a", 1, 0));

        String text = controller.prometheus();

        assertThat(text)
                .contains("# TYPE mesh_circuit_state gauge")
                .contains("mesh_circuit_state{provider=\"mock-a\"} 0")
                .contains("mesh_circuit_state{provider=\"mock-b\"} 0")
                .contains("mesh_cache_entries 1");
    }

    @Test
    void circuitStateGaugeShowsAnOpenCircuit() {
        for (int i = 0; i < 3; i++) {
            breakers.forProvider("mock-a").recordFailure();
        }

        String text = controller.prometheus();

        assertThat(text).contains("mesh_circuit_state{provider=\"mock-a\"} 2")
                .contains("mesh_circuit_state{provider=\"mock-b\"} 0");
    }

    @Test
    void summaryReportsCountsLatencyAndCacheHitRate() {
        metrics.requestSucceeded("miss", "mock-a", 1, 0, 50);
        metrics.requestSucceeded("hit", "mock-a", 0, 0, 1);
        metrics.requestSucceeded("coalesced", "mock-a", 1, 0, 40);
        metrics.requestSucceeded("miss", "mock-b", 1, 0, 130);
        metrics.requestFailed("rate_limited");
        metrics.providerCall("mock-a", "success", 50);

        Map<String, Object> summary = controller.summary();

        Map<?, ?> requests = (Map<?, ?>) summary.get("requests");
        assertThat(requests.get("total")).isEqualTo(5L);
        assertThat(requests.get("byOutcome")).isEqualTo(Map.of("success", 4L, "rate_limited", 1L));
        // 2 of the 4 successful requests came from the cache (hit + coalesced)
        assertThat(summary.get("cacheHitRate")).isEqualTo(0.5);
        assertThat(((LatencySummary) summary.get("latencyMs")).count()).isEqualTo(4);
        Map<?, ?> providers = (Map<?, ?>) summary.get("providers");
        List<Object> providerNames = new ArrayList<>(providers.keySet());
        assertThat(providerNames).containsExactly("mock-a", "mock-b");
        assertThat(((Map<?, ?>) providers.get("mock-a")).get("circuit")).isEqualTo("CLOSED");
    }

    @Test
    void summaryIsEmptyAndSafeBeforeAnyTraffic() {
        Map<String, Object> summary = controller.summary();

        assertThat(summary.get("cacheHitRate")).isEqualTo(0.0);
        assertThat(((Map<?, ?>) summary.get("requests")).get("total")).isEqualTo(0L);
    }

    @Test
    void resetZeroesTheMetrics() {
        metrics.requestSucceeded("miss", "mock-a", 1, 0, 50);

        controller.reset();

        assertThat(metrics.totalRequests()).isZero();
    }
}
