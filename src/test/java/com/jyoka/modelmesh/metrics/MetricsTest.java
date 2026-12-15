package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class MetricsTest {

    private final Metrics metrics = new Metrics();

    private String prometheus() {
        StringBuilder out = new StringBuilder();
        metrics.writePrometheus(out);
        return out.toString();
    }

    @Test
    void countsRequestsByOutcomeCacheAndProvider() {
        metrics.requestSucceeded("miss", "mock-a", 1, 0, 50);
        metrics.requestSucceeded("hit", "mock-a", 0, 0, 1);
        metrics.requestSucceeded("miss", "mock-b", 1, 1, 130);
        metrics.requestFailed("rate_limited");

        assertThat(metrics.totalRequests()).isEqualTo(4);
        assertThat(metrics.requestsByOutcome()).isEqualTo(Map.of("success", 3L, "rate_limited", 1L));
        assertThat(metrics.requestsByCache()).isEqualTo(Map.of("miss", 2L, "hit", 1L));
        assertThat(metrics.requestsByProvider()).isEqualTo(Map.of("mock-a", 2L, "mock-b", 1L));
    }

    @Test
    void failoversAndRetriesAccumulate() {
        metrics.requestSucceeded("miss", "mock-b", 3, 1, 300); // 2 retries, 1 failover
        metrics.requestSucceeded("hit", "mock-a", 0, 0, 1);    // a cache hit makes no retries

        assertThat(metrics.failovers()).isEqualTo(1);
        assertThat(metrics.retries()).isEqualTo(2);
    }

    @Test
    void latencyCoversSuccessfulRequestsOnly() {
        metrics.requestSucceeded("miss", "mock-a", 1, 0, 40);
        metrics.requestSucceeded("miss", "mock-a", 1, 0, 60);
        metrics.requestFailed("provider_error");

        LatencySummary latency = metrics.requestLatency();

        assertThat(latency.count()).isEqualTo(2);
        assertThat(latency.maxMs()).isEqualTo(60);
    }

    @Test
    void providerCallsAreCountedByResultAndTimedOnSuccessOnly() {
        metrics.providerCall("mock-a", "success", 50);
        metrics.providerCall("mock-a", "failure", 300);
        metrics.providerCall("mock-b", "circuit_open", 0);

        Map<String, Map<String, Long>> calls = metrics.providerCallCounts();

        assertThat(calls.get("mock-a")).containsEntry("success", 1L).containsEntry("failure", 1L);
        assertThat(calls.get("mock-b")).containsEntry("circuit_open", 1L);
        assertThat(metrics.providerLatency("mock-a").count()).isEqualTo(1);
        assertThat(metrics.providerLatency("mock-b").count()).isZero();
    }

    @Test
    void rendersPrometheusCounters() {
        metrics.requestSucceeded("miss", "mock-a", 1, 0, 50);
        metrics.requestFailed("timeout");
        metrics.providerCall("mock-a", "success", 50);

        String text = prometheus();

        assertThat(text)
                .contains("# TYPE mesh_requests_total counter")
                .contains("mesh_requests_total{outcome=\"success\",cache=\"miss\",provider=\"mock-a\"} 1")
                .contains("mesh_requests_total{outcome=\"timeout\",cache=\"none\",provider=\"none\"} 1")
                .contains("mesh_provider_calls_total{provider=\"mock-a\",result=\"success\"} 1")
                .contains("mesh_failovers_total 0")
                .contains("mesh_retries_total 0");
    }

    @Test
    void rendersPrometheusHistogramsWithCumulativeBuckets() {
        metrics.requestSucceeded("miss", "mock-a", 1, 0, 50);
        metrics.providerCall("mock-a", "success", 50);

        String text = prometheus();

        assertThat(text)
                .contains("# TYPE mesh_request_duration_seconds histogram")
                .contains("mesh_request_duration_seconds_bucket{le=\"0.025\"} 0")
                .contains("mesh_request_duration_seconds_bucket{le=\"0.05\"} 1")
                .contains("mesh_request_duration_seconds_bucket{le=\"10.0\"} 1")
                .contains("mesh_request_duration_seconds_bucket{le=\"+Inf\"} 1")
                .contains("mesh_request_duration_seconds_sum 0.05")
                .contains("mesh_request_duration_seconds_count 1")
                .contains("mesh_provider_duration_seconds_bucket{provider=\"mock-a\",le=\"0.05\"} 1")
                .contains("mesh_provider_duration_seconds_count{provider=\"mock-a\"} 1");
    }

    @Test
    void escapesQuotesAndBackslashesInLabelValues() {
        metrics.providerCall("we\"ird\\name", "success", 5);

        assertThat(prometheus()).contains("provider=\"we\\\"ird\\\\name\"");
    }

    @Test
    void resetZeroesEverything() {
        metrics.requestSucceeded("miss", "mock-a", 2, 1, 50);
        metrics.providerCall("mock-a", "success", 50);

        metrics.reset();

        assertThat(metrics.totalRequests()).isZero();
        assertThat(metrics.failovers()).isZero();
        assertThat(metrics.retries()).isZero();
        assertThat(metrics.requestLatency().count()).isZero();
        assertThat(metrics.providerCallCounts()).isEmpty();
    }
}
