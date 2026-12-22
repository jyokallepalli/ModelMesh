package com.jyoka.modelmesh.metrics;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * The gateway's metrics: counters plus latency histograms, kept in memory with no
 * external dependency, and rendered in the Prometheus text format.
 *
 * Request metrics (recorded once per request):
 *   outcome: success, rate_limited, provider_error, timeout, circuit_open, error
 *   cache:   hit, miss, coalesced, bypass (none for failed requests)
 *   latency: end-to-end latency of successful requests
 *
 * Provider metrics (recorded per provider tried):
 *   result: success, failure (all retries used up), circuit_open (call rejected by the breaker)
 *   latency: of successful provider calls
 */
@Component
public class Metrics {

    private record RequestKey(String outcome, String cache, String provider) {}

    private record CallKey(String provider, String result) {}

    private static final long[] BOUNDS_MS = {5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000};

    private final ConcurrentHashMap<RequestKey, LongAdder> requests = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CallKey, LongAdder> providerCalls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LatencyHistogram> providerLatency = new ConcurrentHashMap<>();
    private final LatencyHistogram requestLatency = new LatencyHistogram();
    private final LongAdder failovers = new LongAdder();
    private final LongAdder retries = new LongAdder();
    private final ConcurrentHashMap<String, LongAdder> inputTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> outputTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> costMicroUsd = new ConcurrentHashMap<>();
    private final LongAdder hedgesFired = new LongAdder();
    private final LongAdder hedgesWon = new LongAdder();
    private final ConcurrentHashMap<String, LongAdder> authRejections = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> tenantRequests = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> tenantInputTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> tenantOutputTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> tenantCostMicroUsd = new ConcurrentHashMap<>();

    // ---- recording ----

    public void requestSucceeded(String cache, String provider, int attempts, int failoverCount,
                                 long latencyMs) {
        requests.computeIfAbsent(new RequestKey("success", cache, provider), k -> new LongAdder())
                .increment();
        failovers.add(failoverCount);
        retries.add(Math.max(0, attempts - 1));
        requestLatency.record(latencyMs);
    }

    public void requestFailed(String outcome) {
        requests.computeIfAbsent(new RequestKey(outcome, "none", "none"), k -> new LongAdder())
                .increment();
    }

    public void providerCall(String provider, String result, long latencyMs) {
        providerCalls.computeIfAbsent(new CallKey(provider, result), k -> new LongAdder()).increment();
        if (result.equals("success")) {
            providerLatency.computeIfAbsent(provider, k -> new LatencyHistogram()).record(latencyMs);
        }
    }

    /** A request was turned away by authentication. reason: missing_key, invalid_key, forbidden, bad_path. */
    public void authRejected(String reason) {
        authRejections.computeIfAbsent(reason, k -> new LongAdder()).increment();
    }

    /** A request from an authenticated tenant reached the pipeline (whatever its outcome). */
    public void tenantRequest(String tenant) {
        tenantRequests.computeIfAbsent(tenant, k -> new LongAdder()).increment();
    }

    /** Tokens a tenant's requests used (reported by the provider, or estimated for providers that do not report). */
    public void tenantTokens(String tenant, long input, long output) {
        tenantInputTokens.computeIfAbsent(tenant, k -> new LongAdder()).add(Math.max(0, input));
        tenantOutputTokens.computeIfAbsent(tenant, k -> new LongAdder()).add(Math.max(0, output));
    }

    /** What a tenant's answers cost, in US dollars (usage times the answering provider's configured prices). */
    public void tenantCost(String tenant, double usd) {
        if (usd > 0) {
            tenantCostMicroUsd.computeIfAbsent(tenant, k -> new LongAdder()).add(Math.round(usd * 1_000_000));
        }
    }

    /** tenant -> dollars spent, to the millionth of a dollar. */
    public Map<String, Double> costByTenant() {
        Map<String, Double> out = new TreeMap<>();
        tenantCostMicroUsd.forEach((tenant, micros) -> out.put(tenant, micros.sum() / 1_000_000.0));
        return out;
    }

    /** tenant -> {inputTokens, outputTokens}. */
    public Map<String, Map<String, Long>> tokensByTenant() {
        Map<String, Map<String, Long>> out = new TreeMap<>();
        tenantInputTokens.forEach((tenant, in) -> {
            Map<String, Long> entry = new java.util.LinkedHashMap<>();
            entry.put("inputTokens", in.sum());
            entry.put("outputTokens", tenantOutputTokens.getOrDefault(tenant, new LongAdder()).sum());
            out.put(tenant, entry);
        });
        return out;
    }

    public Map<String, Long> authRejections() {
        Map<String, Long> out = new TreeMap<>();
        authRejections.forEach((reason, count) -> out.put(reason, count.sum()));
        return out;
    }

    public Map<String, Long> requestsByTenant() {
        Map<String, Long> out = new TreeMap<>();
        tenantRequests.forEach((tenant, count) -> out.put(tenant, count.sum()));
        return out;
    }

    public void reset() {
        authRejections.clear();
        tenantRequests.clear();
        tenantInputTokens.clear();
        tenantOutputTokens.clear();
        tenantCostMicroUsd.clear();
        requests.clear();
        providerCalls.clear();
        providerLatency.clear();
        requestLatency.reset();
        failovers.reset();
        retries.reset();
        hedgesFired.reset();
        hedgesWon.reset();
        inputTokens.clear();
        outputTokens.clear();
        costMicroUsd.clear();
    }

    /** Tokens used by one provider call, and what it cost in millionths of a US dollar. */
    public void tokensUsed(String provider, long input, long output, long costMicros) {
        inputTokens.computeIfAbsent(provider, k -> new LongAdder()).add(Math.max(0, input));
        outputTokens.computeIfAbsent(provider, k -> new LongAdder()).add(Math.max(0, output));
        costMicroUsd.computeIfAbsent(provider, k -> new LongAdder()).add(Math.max(0, costMicros));
    }

    /** provider -> {inputTokens, outputTokens, costUsd}, for providers that report usage. */
    public Map<String, Map<String, Object>> usage() {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        inputTokens.forEach((provider, in) -> {
            Map<String, Object> entry = new java.util.LinkedHashMap<>();
            entry.put("inputTokens", in.sum());
            entry.put("outputTokens", outputTokens.getOrDefault(provider, new LongAdder()).sum());
            entry.put("costUsd", costMicroUsd.getOrDefault(provider, new LongAdder()).sum() / 1_000_000.0);
            out.put(provider, entry);
        });
        return out;
    }

    /** A second provider was asked because the first was slow. */
    public void hedgeFired() {
        hedgesFired.increment();
    }

    /** The hedged (second) provider answered first. */
    public void hedgeWon() {
        hedgesWon.increment();
    }


    // ---- reading ----

    public long totalRequests() {
        return requests.values().stream().mapToLong(LongAdder::sum).sum();
    }

    public Map<String, Long> requestsByOutcome() {
        Map<String, Long> out = new TreeMap<>();
        requests.forEach((key, count) -> out.merge(key.outcome(), count.sum(), Long::sum));
        return out;
    }

    /** Successful requests by cache status. */
    public Map<String, Long> requestsByCache() {
        Map<String, Long> out = new TreeMap<>();
        requests.forEach((key, count) -> {
            if (key.outcome().equals("success")) {
                out.merge(key.cache(), count.sum(), Long::sum);
            }
        });
        return out;
    }

    /** Successful requests by the provider that answered. */
    public Map<String, Long> requestsByProvider() {
        Map<String, Long> out = new TreeMap<>();
        requests.forEach((key, count) -> {
            if (key.outcome().equals("success")) {
                out.merge(key.provider(), count.sum(), Long::sum);
            }
        });
        return out;
    }

    public long failovers() {
        return failovers.sum();
    }

    public long hedgesFired() {
        return hedgesFired.sum();
    }

    public long hedgesWon() {
        return hedgesWon.sum();
    }

    public long retries() {
        return retries.sum();
    }

    public LatencySummary requestLatency() {
        return requestLatency.summary();
    }

    /** provider -> result -> count */
    public Map<String, Map<String, Long>> providerCallCounts() {
        Map<String, Map<String, Long>> out = new TreeMap<>();
        providerCalls.forEach((key, count) ->
                out.computeIfAbsent(key.provider(), p -> new LinkedHashMap<>()).put(key.result(), count.sum()));
        return out;
    }

    public LatencySummary providerLatency(String provider) {
        LatencyHistogram histogram = providerLatency.get(provider);
        return histogram == null ? new LatencyHistogram().summary() : histogram.summary();
    }

    // ---- Prometheus text format ----

    public void writePrometheus(StringBuilder out) {
        out.append("# HELP mesh_requests_total Requests by outcome, cache status and answering provider.\n");
        out.append("# TYPE mesh_requests_total counter\n");
        requests.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<RequestKey, LongAdder> e) -> e.getKey().outcome())
                        .thenComparing(e -> e.getKey().cache())
                        .thenComparing(e -> e.getKey().provider()))
                .forEach(e -> line(out, "mesh_requests_total",
                        labels("outcome", e.getKey().outcome(), "cache", e.getKey().cache(),
                                "provider", e.getKey().provider()),
                        e.getValue().sum()));

        out.append("# HELP mesh_failovers_total Providers passed over before one answered.\n");
        out.append("# TYPE mesh_failovers_total counter\n");
        line(out, "mesh_failovers_total", "", failovers.sum());

        out.append("# HELP mesh_retries_total Extra attempts made on a provider after a failure.\n");
        out.append("# TYPE mesh_retries_total counter\n");
        line(out, "mesh_retries_total", "", retries.sum());

        out.append("# HELP mesh_hedges_fired_total Requests where a second provider was asked because the first was slow.\n");
        out.append("# TYPE mesh_hedges_fired_total counter\n");
        line(out, "mesh_hedges_fired_total", "", hedgesFired.sum());

        out.append("# HELP mesh_hedges_won_total Hedged requests where the second provider answered first.\n");
        out.append("# TYPE mesh_hedges_won_total counter\n");
        line(out, "mesh_hedges_won_total", "", hedgesWon.sum());

        if (!authRejections.isEmpty()) {
            out.append("# HELP mesh_auth_rejected_total Requests turned away by authentication, by reason.\n");
            out.append("# TYPE mesh_auth_rejected_total counter\n");
            new TreeMap<>(authRejections).forEach((reason, count) ->
                    line(out, "mesh_auth_rejected_total", labels("reason", reason), count.sum()));
        }
        if (!tenantRequests.isEmpty()) {
            out.append("# HELP mesh_tenant_requests_total Requests per authenticated tenant.\n");
            out.append("# TYPE mesh_tenant_requests_total counter\n");
            new TreeMap<>(tenantRequests).forEach((tenant, count) ->
                    line(out, "mesh_tenant_requests_total", labels("tenant", tenant), count.sum()));
        }

        if (!tenantInputTokens.isEmpty()) {
            out.append("# HELP mesh_tenant_tokens_total Tokens used per tenant (estimated for providers that do not report them).\n");
            out.append("# TYPE mesh_tenant_tokens_total counter\n");
            new TreeMap<>(tenantInputTokens).forEach((tenant, in) -> {
                line(out, "mesh_tenant_tokens_total", labels("tenant", tenant, "direction", "input"), in.sum());
                line(out, "mesh_tenant_tokens_total", labels("tenant", tenant, "direction", "output"),
                        tenantOutputTokens.getOrDefault(tenant, new LongAdder()).sum());
            });
        }

        if (!tenantCostMicroUsd.isEmpty()) {
            out.append("# HELP mesh_tenant_cost_usd_total Cost of answers per tenant in US dollars (usage times the "
                    + "answering provider's configured prices; cache hits cost nothing).\n");
            out.append("# TYPE mesh_tenant_cost_usd_total counter\n");
            new TreeMap<>(tenantCostMicroUsd).forEach((tenant, micros) ->
                    line(out, "mesh_tenant_cost_usd_total", labels("tenant", tenant), micros.sum() / 1_000_000.0));
        }

        if (!inputTokens.isEmpty()) {
            out.append("# HELP mesh_tokens_total Tokens used, as reported by the provider.\n");
            out.append("# TYPE mesh_tokens_total counter\n");
            new TreeMap<>(inputTokens).forEach((provider, in) -> {
                String label = "provider=\"" + escapeLabel(provider) + "\"";
                line(out, "mesh_tokens_total", label + ",direction=\"input\"", in.sum());
                line(out, "mesh_tokens_total", label + ",direction=\"output\"",
                        outputTokens.getOrDefault(provider, new LongAdder()).sum());
            });
            out.append("# HELP mesh_cost_usd_total Estimated spend in US dollars, from the configured token prices.\n");
            out.append("# TYPE mesh_cost_usd_total counter\n");
            new TreeMap<>(costMicroUsd).forEach((provider, micros) ->
                    line(out, "mesh_cost_usd_total", "provider=\"" + escapeLabel(provider) + "\"", micros.sum() / 1_000_000.0));
        }

        out.append("# HELP mesh_request_duration_seconds End-to-end latency of successful requests.\n");
        out.append("# TYPE mesh_request_duration_seconds histogram\n");
        histogramSeries(out, "mesh_request_duration_seconds", "", requestLatency);

        out.append("# HELP mesh_provider_calls_total Calls per provider by result "
                + "(success, failure, circuit_open, busy, shed, deadline).\n");
        out.append("# TYPE mesh_provider_calls_total counter\n");
        providerCalls.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<CallKey, LongAdder> e) -> e.getKey().provider())
                        .thenComparing(e -> e.getKey().result()))
                .forEach(e -> line(out, "mesh_provider_calls_total",
                        labels("provider", e.getKey().provider(), "result", e.getKey().result()),
                        e.getValue().sum()));

        out.append("# HELP mesh_provider_duration_seconds Latency of successful provider calls.\n");
        out.append("# TYPE mesh_provider_duration_seconds histogram\n");
        new TreeMap<>(providerLatency).forEach((provider, histogram) ->
                histogramSeries(out, "mesh_provider_duration_seconds", labels("provider", provider), histogram));
        concurrencyGauges(out);
        jobAndIdempotencyMetrics(out);
    }

    private final ConcurrentHashMap<String, LongAdder> canaryAssigned = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> shadowResults = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> shadowSums = new ConcurrentHashMap<>();

    /** A request was sent to the canary provider first. */
    public void canaryAssigned(String provider) {
        canaryAssigned.computeIfAbsent(provider, k -> new LongAdder()).increment();
    }

    /**
     * What a shadow call came to: result is same, different, error or dropped. The sums let a dashboard compare the shadow with the
     * real answers to the same requests: latency in ms, cost in micro-dollars and output tokens.
     */
    public void shadowResult(String provider, String result, long shadowMs, long primaryMs, double shadowCostUsd,
                             double primaryCostUsd, long shadowOutTokens, long primaryOutTokens) {
        shadowResults.computeIfAbsent(provider + "|" + result, k -> new LongAdder()).increment();
        if (result.equals("same") || result.equals("different")) {
            shadowSums.computeIfAbsent(provider + "|latency_ms", k -> new LongAdder()).add(shadowMs);
            shadowSums.computeIfAbsent(provider + "|primary_latency_ms", k -> new LongAdder()).add(primaryMs);
            shadowSums.computeIfAbsent(provider + "|cost_micro_usd", k -> new LongAdder()).add(Math.round(shadowCostUsd * 1e6));
            shadowSums.computeIfAbsent(provider + "|primary_cost_micro_usd", k -> new LongAdder())
                    .add(Math.round(primaryCostUsd * 1e6));
            shadowSums.computeIfAbsent(provider + "|output_tokens", k -> new LongAdder()).add(shadowOutTokens);
            shadowSums.computeIfAbsent(provider + "|primary_output_tokens", k -> new LongAdder()).add(primaryOutTokens);
        }
    }

    private final LongAdder budgetRejected = new LongAdder();
    private final LongAdder budgetStoreErrors = new LongAdder();

    /** A request was refused because its tenant had used its budget. */
    public void budgetRejected() {
        budgetRejected.increment();
    }

    /** The budget store failed and the request was let through without a check. */
    public void budgetStoreError() {
        budgetStoreErrors.increment();
    }

    private final ConcurrentHashMap<String, LongAdder> idempotency = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> jobsFinished = new ConcurrentHashMap<>();
    private volatile Supplier<long[]> jobSource = null;

    /** result: new, replay, in_progress, mismatch or error (the store was unreachable). */
    public void idempotency(String result) {
        idempotency.computeIfAbsent(result, k -> new LongAdder()).increment();
    }

    /** outcome: succeeded, failed, retried or superseded (the job was handed to another worker meanwhile). */
    public void jobFinished(String outcome) {
        jobsFinished.computeIfAbsent(outcome, k -> new LongAdder()).increment();
    }

    /** The job queue tells the metrics where to read {jobs waiting, jobs being worked on}. */
    public void setJobSource(Supplier<long[]> source) {
        this.jobSource = source;
    }

    private void jobAndIdempotencyMetrics(StringBuilder out) {
        if (!canaryAssigned.isEmpty()) {
            out.append("# HELP mesh_canary_requests_total Requests sent first to the canary provider.\n");
            out.append("# TYPE mesh_canary_requests_total counter\n");
            new TreeMap<>(canaryAssigned).forEach((p, n) ->
                    line(out, "mesh_canary_requests_total", labels("provider", p), n.sum()));
        }
        if (!shadowResults.isEmpty()) {
            out.append("# HELP mesh_shadow_requests_total Background shadow calls by provider and result "
                    + "(same, different, error, dropped).\n");
            out.append("# TYPE mesh_shadow_requests_total counter\n");
            new TreeMap<>(shadowResults).forEach((k, n) -> {
                String[] parts = k.split("\\|", 2);
                line(out, "mesh_shadow_requests_total", labels("provider", parts[0], "result", parts[1]), n.sum());
            });
            out.append("# HELP mesh_shadow_sum Sums over the shadow calls that finished, next to the same sums for the real answers "
                    + "to those requests (latency in ms, cost in micro-dollars, output tokens).\n");
            out.append("# TYPE mesh_shadow_sum counter\n");
            new TreeMap<>(shadowSums).forEach((k, n) -> {
                String[] parts = k.split("\\|", 2);
                line(out, "mesh_shadow_sum", labels("provider", parts[0], "what", parts[1]), n.sum());
            });
        }
        if (budgetRejected.sum() > 0) {
            out.append("# HELP mesh_budget_rejected_total Requests refused because the tenant had used its budget.\n");
            out.append("# TYPE mesh_budget_rejected_total counter\n");
            line(out, "mesh_budget_rejected_total", "", budgetRejected.sum());
        }
        if (budgetStoreErrors.sum() > 0) {
            out.append("# HELP mesh_budget_store_errors_total Budget checks skipped because the store failed.\n");
            out.append("# TYPE mesh_budget_store_errors_total counter\n");
            line(out, "mesh_budget_store_errors_total", "", budgetStoreErrors.sum());
        }
        if (!idempotency.isEmpty()) {
            out.append("# HELP mesh_idempotent_requests_total Requests that carried an Idempotency-Key, by result "
                    + "(new, replay, in_progress, mismatch, error).\n");
            out.append("# TYPE mesh_idempotent_requests_total counter\n");
            new TreeMap<>(idempotency).forEach((result, n) ->
                    line(out, "mesh_idempotent_requests_total", labels("result", result), n.sum()));
        }
        Supplier<long[]> source = jobSource;
        if (source != null) {
            long[] g;
            try {
                g = source.get();
            } catch (RuntimeException e) {
                g = null; // the queue's store is unreachable right now: leave the gauges out
            }
            if (g != null && g.length >= 2) {
                out.append("# HELP mesh_jobs_queued Jobs waiting for a worker.\n");
                out.append("# TYPE mesh_jobs_queued gauge\n");
                line(out, "mesh_jobs_queued", "", g[0]);
                out.append("# HELP mesh_jobs_running Jobs a worker is running right now.\n");
                out.append("# TYPE mesh_jobs_running gauge\n");
                line(out, "mesh_jobs_running", "", g[1]);
            }
        }
        if (!jobsFinished.isEmpty()) {
            out.append("# HELP mesh_jobs_finished_total Jobs this instance has worked on, by outcome "
                    + "(succeeded, failed, retried, superseded).\n");
            out.append("# TYPE mesh_jobs_finished_total counter\n");
            new TreeMap<>(jobsFinished).forEach((outcome, n) ->
                    line(out, "mesh_jobs_finished_total", labels("outcome", outcome), n.sum()));
        }
    }

    private volatile Supplier<Map<String, double[]>> concurrencySource = Map::of;

    /** The gateway tells the metrics where to read, per provider, {adaptive limit (-1 = off), calls in flight}. */
    public void setConcurrencySource(Supplier<Map<String, double[]>> source) {
        this.concurrencySource = source == null ? Map::of : source;
    }

    private void concurrencyGauges(StringBuilder out) {
        Map<String, double[]> gauges = new TreeMap<>(concurrencySource.get());
        if (gauges.isEmpty()) {
            return;
        }
        out.append("# HELP mesh_provider_inflight Calls to the provider in flight right now.\n");
        out.append("# TYPE mesh_provider_inflight gauge\n");
        gauges.forEach((provider, g) -> line(out, "mesh_provider_inflight", labels("provider", provider), g[1]));
        if (gauges.values().stream().anyMatch(g -> g[0] >= 0)) {
            out.append("# HELP mesh_provider_concurrency_limit Adaptive concurrency limit of the provider "
                    + "(calls beyond it are shed).\n");
            out.append("# TYPE mesh_provider_concurrency_limit gauge\n");
            gauges.forEach((provider, g) -> {
                if (g[0] >= 0) {
                    line(out, "mesh_provider_concurrency_limit", labels("provider", provider), g[0]);
                }
            });
        }
    }

    public static String escapeLabel(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String labels(String... keyValuePairs) {
        StringJoiner joined = new StringJoiner(",");
        for (int i = 0; i < keyValuePairs.length; i += 2) {
            joined.add(keyValuePairs[i] + "=\"" + escapeLabel(keyValuePairs[i + 1]) + "\"");
        }
        return joined.toString();
    }

    private static void line(StringBuilder out, String name, String labels, Object value) {
        out.append(name);
        if (!labels.isEmpty()) {
            out.append('{').append(labels).append('}');
        }
        out.append(' ').append(value).append('\n');
    }

    private static void histogramSeries(StringBuilder out, String name, String baseLabels,
                                        LatencyHistogram histogram) {
        String prefix = baseLabels.isEmpty() ? "" : baseLabels + ",";
        for (long bound : BOUNDS_MS) {
            line(out, name + "_bucket", prefix + "le=\"" + (bound / 1000.0) + "\"",
                    histogram.countAtMost(bound));
        }
        long total = Math.max(histogram.count(), histogram.countAtMost(BOUNDS_MS[BOUNDS_MS.length - 1]));
        line(out, name + "_bucket", prefix + "le=\"+Inf\"", total);
        line(out, name + "_sum", baseLabels, histogram.sumMs() / 1000.0);
        line(out, name + "_count", baseLabels, total);
    }
}
