package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.resilience.CircuitBreaker;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.routing.Router;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET  /metrics              Prometheus text format (for Prometheus and Grafana)
 * GET  /admin/metrics        the same numbers as JSON, with percentiles worked out
 * POST /admin/metrics/reset  zero the counters (use between load-test runs)
 *
 * /metrics is public by default (so Prometheus can scrape it); /admin/** needs an admin key
 * when authentication is on (mesh.auth.enabled=true).
 */
@RestController
public class MetricsController {
    private final Metrics metrics;
    private final CircuitBreakers breakers;
    private final ResponseCache cache;
    private final Router router;

    public MetricsController(Metrics metrics, CircuitBreakers breakers, ResponseCache cache, Router router) {
        this.metrics = metrics;
        this.breakers = breakers;
        this.cache = cache;
        this.router = router;
    }

    @GetMapping(value = "/metrics", produces = "text/plain;charset=UTF-8")
    public String prometheus() {
        StringBuilder out = new StringBuilder();
        metrics.writePrometheus(out);

        out.append("# HELP mesh_circuit_state Circuit breaker state per provider (0 closed, 1 half-open, 2 open).\n");
        out.append("# TYPE mesh_circuit_state gauge\n");
        for (Provider provider : router.providers()) {
            out.append("mesh_circuit_state{provider=\"").append(Metrics.escapeLabel(provider.name()))
                    .append("\"} ").append(stateCode(breakers.stateOf(provider.name()))).append('\n');
        }

        out.append("# HELP mesh_provider_latency_ewma_ms Moving average of provider latency used for routing.\n");
        out.append("# TYPE mesh_provider_latency_ewma_ms gauge\n");
        for (Provider provider : router.providers()) {
            out.append("mesh_provider_latency_ewma_ms{provider=\"").append(Metrics.escapeLabel(provider.name()))
                    .append("\"} ").append(router.latencyEwma(provider.name())).append('\n');
        }

        out.append("# HELP mesh_cache_entries Responses currently held in the cache.\n");
        out.append("# TYPE mesh_cache_entries gauge\n");
        out.append("mesh_cache_entries ").append(cache.size()).append('\n');
        return out.toString();
    }

    @GetMapping("/admin/metrics")
    public Map<String, Object> summary() {
        Map<String, Long> byOutcome = metrics.requestsByOutcome();
        Map<String, Long> byCache = metrics.requestsByCache();
        long successes = byOutcome.getOrDefault("success", 0L);
        long fromCache = byCache.getOrDefault("hit", 0L) + byCache.getOrDefault("coalesced", 0L);

        Map<String, Object> requests = new LinkedHashMap<>();
        requests.put("total", metrics.totalRequests());
        requests.put("byOutcome", byOutcome);
        requests.put("byCache", byCache);
        requests.put("byProvider", metrics.requestsByProvider());

        Map<String, Object> providers = new LinkedHashMap<>();
        Map<String, Map<String, Long>> calls = metrics.providerCallCounts();
        for (Provider provider : router.providers()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("calls", calls.getOrDefault(provider.name(), Map.of()));
            entry.put("latencyMs", metrics.providerLatency(provider.name()));
            entry.put("circuit", breakers.stateOf(provider.name()).name());
            entry.put("latencyEwmaMs", Math.round(router.latencyEwma(provider.name()) * 10) / 10.0);
            providers.put(provider.name(), entry);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requests", requests);
        out.put("cacheHitRate", successes == 0 ? 0.0 : Math.round(fromCache * 1000.0 / successes) / 1000.0);
        out.put("failovers", metrics.failovers());
        out.put("retries", metrics.retries());
        Map<String, Object> hedges = new LinkedHashMap<>();
        hedges.put("fired", metrics.hedgesFired());
        hedges.put("won", metrics.hedgesWon());
        out.put("hedges", hedges);
        out.put("usage", metrics.usage());
        out.put("tenants", metrics.requestsByTenant());
        out.put("tenantTokens", metrics.tokensByTenant());
        out.put("tenantCostUsd", metrics.costByTenant());
        out.put("authRejected", metrics.authRejections());
        out.put("latencyMs", metrics.requestLatency());
        out.put("providers", providers);
        out.put("cacheEntries", cache.size());
        return out;
    }

    @PostMapping("/admin/metrics/reset")
    public Map<String, String> reset() {
        metrics.reset();
        return Map.of("status", "reset");
    }

    private static int stateCode(CircuitBreaker.State state) {
        return switch (state) {
            case CLOSED -> 0;
            case HALF_OPEN -> 1;
            case OPEN -> 2;
        };
    }
}
