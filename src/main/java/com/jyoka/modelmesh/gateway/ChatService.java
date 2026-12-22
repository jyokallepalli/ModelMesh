package com.jyoka.modelmesh.gateway;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.budget.BudgetExceededException;
import com.jyoka.modelmesh.budget.BudgetService;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.tracing.Tracer;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.Completion;
import com.jyoka.modelmesh.provider.DeadlineExceededException;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.provider.StreamInterruptedException;
import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.routing.InvalidRequestException;
import com.jyoka.modelmesh.routing.NoCapableProviderException;
import com.jyoka.modelmesh.routing.RouteOptions;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The full request pipeline:
 *
 *   1. rate limit the client (token bucket; per tenant when authentication is on)
 *   2. look in the response cache (per tenant when authentication is on)
 *   3. if the same prompt is already being answered, wait for that answer
 *      instead of calling a provider again (request coalescing)
 *   4. otherwise call the gateway (routing, retries, failover), cache the answer
 *
 * Streaming (see {@link #stream}) follows the same steps except request coalescing.
 *
 * Only successful answers are cached. A request with Cache-Control: no-cache
 * skips steps 2 and 3 but still stores its fresh answer. Every request is
 * counted in the metrics, with its outcome and (for successes) its latency.
 */
@Component
public class ChatService {

    /**
     * cache is one of: hit, miss, coalesced, bypass.
     * usage is what this request itself cost in tokens: zero for a hit or a coalesced request
     * (no provider call of its own), estimated for providers that do not report tokens.
     * costUsd is that usage at the answering provider's configured prices (0 when no prices are set).
     */
    public record ChatResult(String text, String provider, int attempts, int failovers, String cache,
                             String model, Usage usage, String finishReason, double costUsd) {
        public ChatResult(String text, String provider, int attempts, int failovers, String cache,
                          String model, Usage usage, String finishReason) {
            this(text, provider, attempts, failovers, cache, model, usage, finishReason, 0.0);
        }

        public ChatResult(String text, String provider, int attempts, int failovers, String cache) {
            this(text, provider, attempts, failovers, cache, provider, Usage.NONE, "stop", 0.0);
        }
    }

    private final RateLimiter rateLimiter;
    private final ResponseCache cache;
    private final Gateway gateway;
    private final Metrics metrics;
    private final BudgetService budget;
    private final ConcurrentHashMap<String, CompletableFuture<GatewayResult>> inFlight =
            new ConcurrentHashMap<>();

    public ChatService(RateLimiter rateLimiter, ResponseCache cache, Gateway gateway) {
        this(rateLimiter, cache, gateway, new Metrics());
    }

    public ChatService(RateLimiter rateLimiter, ResponseCache cache, Gateway gateway, Metrics metrics) {
        this(rateLimiter, cache, gateway, metrics, BudgetService.disabled());
    }

    @Autowired
    public ChatService(RateLimiter rateLimiter, ResponseCache cache, Gateway gateway, Metrics metrics,
                       BudgetService budget) {
        this.rateLimiter = rateLimiter;
        this.cache = cache;
        this.gateway = gateway;
        this.metrics = metrics;
        this.budget = budget;
    }

    /**
     * Refuses the tenant with BudgetExceededException when it has used its budget for the current period. Called before
     * every provider call and when a job is accepted; cache hits and shared answers do not need it.
     */
    public void checkBudget(String tenant) {
        budget.check(tenant);
    }

    /** Same as the four-argument form with no tenant (authentication off). */
    public ChatResult handle(ChatRequest request, String routeBy, boolean bypassCache) {
        return handle(request, routeBy, bypassCache, null);
    }

    /**
     * tenant is the authenticated tenant, or null when authentication is off. With a tenant,
     * the rate limit and the cache are both per tenant, and the clientId in the request body
     * is ignored (it is chosen by the caller, so it cannot be trusted to name a limit).
     */
    public ChatResult handle(ChatRequest request, String routeBy, boolean bypassCache, String tenant) {
        return ask(request, RouteOptions.of(routeBy).withTenant(tenant), bypassCache);
    }

    /** Puts what happened to the request on its span (the current one is the request's own server span). */
    private static void traceOutcome(String tenant, String cache, String provider, String failure) {
        var span = Tracer.current();
        if (tenant != null) {
            span.attr("mesh.tenant", tenant);
        }
        if (cache != null) {
            span.attr("mesh.cache", cache);
        }
        if (provider != null) {
            span.attr("mesh.provider", provider);
        }
        if (failure != null) {
            span.attr("mesh.failure", failure);
        }
    }

    /**
     * The same, with everything the request asks of the router: strategy, required capabilities,
     * a cost budget, a deadline and the tenant (see {@link RouteOptions}).
     */
    public ChatResult ask(ChatRequest request, RouteOptions options, boolean bypassCache) {
        return ask(request, options, bypassCache, true);
    }

    /**
     * Charges the caller's rate limit. The job API does this once when a job is accepted, so that the worker
     * running it later does not charge it a second time ({@link #askForJob}).
     */
    public void checkRateLimit(String tenant, String clientId) {
        rateLimiter.check(tenant != null ? "tenant:" + tenant : clientId);
    }

    /** The same as {@link #ask} but without the rate limit, which was charged when the job was accepted. */
    public ChatResult askForJob(ChatRequest request, RouteOptions options, boolean bypassCache) {
        return ask(request, options, bypassCache, false);
    }

    private ChatResult ask(ChatRequest request, RouteOptions options, boolean bypassCache, boolean chargeRateLimit) {
        long start = System.nanoTime();
        String tenant = options.tenant();
        if (tenant != null) {
            metrics.tenantRequest(tenant);
        }
        try {
            ChatResult result = process(request, options, bypassCache, chargeRateLimit);
            metrics.requestSucceeded(result.cache(), result.provider(), result.attempts(),
                    result.failovers(), (System.nanoTime() - start) / 1_000_000);
            recordTenantUsage(tenant, result);
            traceOutcome(tenant, result.cache(), result.provider(), null);
            return result;
        } catch (RuntimeException e) {
            String outcome = outcomeOf(e);
            metrics.requestFailed(outcome);
            traceOutcome(tenant, null, null, outcome);
            throw e;
        }
    }

    /**
     * Like {@link #handle}, but the answer is sent to the sink piece by piece as the provider
     * produces it. A cache hit is sent as one piece. A fresh answer is cached once it has
     * completed. Streams are not coalesced: two identical streams each call a provider.
     * If every provider fails before sending anything, this throws like handle does; once text
     * has been sent, a provider failure throws StreamInterruptedException.
     */
    public ChatResult stream(ChatRequest request, String routeBy, boolean bypassCache, String tenant,
                             StreamSink sink) {
        return askStreaming(request, RouteOptions.of(routeBy).withTenant(tenant), bypassCache, sink);
    }

    /** Streaming with the full set of routing options, as {@link #ask} is for plain answers. */
    public ChatResult askStreaming(ChatRequest request, RouteOptions options, boolean bypassCache,
                                   StreamSink sink) {
        long start = System.nanoTime();
        String tenant = options.tenant();
        if (tenant != null) {
            metrics.tenantRequest(tenant);
        }
        try {
            ChatResult result = processStream(request, options, bypassCache, sink);
            metrics.requestSucceeded(result.cache(), result.provider(), result.attempts(),
                    result.failovers(), (System.nanoTime() - start) / 1_000_000);
            recordTenantUsage(tenant, result);
            traceOutcome(tenant, result.cache(), result.provider(), null);
            return result;
        } catch (RuntimeException e) {
            String outcome = outcomeOf(e);
            metrics.requestFailed(outcome);
            traceOutcome(tenant, null, null, outcome);
            throw e;
        }
    }

    private ChatResult processStream(ChatRequest request, RouteOptions options, boolean bypassCache,
                                     StreamSink sink) {
        String tenant = options.tenant();
        rateLimiter.check(tenant != null ? "tenant:" + tenant : request.clientId());
        String key = ResponseCache.keyFor(tenant, request.prompt(), options.requires());

        if (!bypassCache) {
            Optional<GatewayResult> cached = cache.get(key);
            if (cached.isPresent()) {
                ChatResult hit = hit(cached.get());
                sink.start(hit.provider(), hit.model());
                sink.delta(hit.text());
                return hit;
            }
        }
        checkBudget(tenant);
        GatewayResult fresh = gateway.routeStream(request, options, sink);
        cache.put(key, fresh);
        return from(fresh, bypassCache ? "bypass" : "miss");
    }

    private void recordTenantUsage(String tenant, ChatResult result) {
        if (tenant != null && result.usage() != null && result.usage().totalTokens() > 0) {
            metrics.tenantTokens(tenant, result.usage().inputTokens(), result.usage().outputTokens());
        }
        if (tenant != null && result.costUsd() > 0) {
            metrics.tenantCost(tenant, result.costUsd());
            budget.charge(tenant, result.costUsd());
        }
    }

    private ChatResult process(ChatRequest request, RouteOptions options, boolean bypassCache,
                               boolean chargeRateLimit) {
        String tenant = options.tenant();
        if (chargeRateLimit) {
            checkRateLimit(tenant, request.clientId());
        }
        // An answer is only reused for a request that asks for the same capabilities.
        String key = ResponseCache.keyFor(tenant, request.prompt(), options.requires());

        if (bypassCache) {
            checkBudget(tenant);
            GatewayResult fresh = gateway.route(request, options);
            cache.put(key, fresh);
            return from(fresh, "bypass");
        }

        Optional<GatewayResult> cached = cache.get(key);
        if (cached.isPresent()) {
            return hit(cached.get());
        }

        CompletableFuture<GatewayResult> mine = new CompletableFuture<>();
        CompletableFuture<GatewayResult> leader = inFlight.putIfAbsent(key, mine);
        if (leader != null) {
            return awaitLeader(leader);
        }
        try {
            // another request may have finished between our cache check and becoming the leader
            cached = cache.get(key);
            if (cached.isPresent()) {
                mine.complete(cached.get());
                return hit(cached.get());
            }
            checkBudget(tenant);
            GatewayResult result = gateway.route(request, options);
            cache.put(key, result);
            mine.complete(result);
            return from(result, "miss");
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    private ChatResult awaitLeader(CompletableFuture<GatewayResult> leader) {
        try {
            return from(leader.get(), "coalesced");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException("interrupted while waiting for an identical request");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new ProviderException("identical request failed: " + e.getCause());
        }
    }

    private static String outcomeOf(RuntimeException e) {
        if (e instanceof RateLimitExceededException) {
            return "rate_limited";
        }
        if (e instanceof BudgetExceededException) {
            return "budget_exceeded";
        }
        if (e instanceof StreamInterruptedException) {
            return "stream_interrupted";
        }
        if (e instanceof DeadlineExceededException) {
            return "deadline_exceeded";
        }
        if (e instanceof ProviderTimeoutException) {
            return "timeout";
        }
        if (e instanceof NoCapableProviderException) {
            return "no_capable_provider";
        }
        if (e instanceof InvalidRequestException) {
            return "invalid_request";
        }
        if (e instanceof CircuitOpenException) {
            return "circuit_open";
        }
        if (e instanceof ProviderException) {
            return "provider_error";
        }
        return "error";
    }

    /**
     * A fresh answer costs its tokens. A coalesced request shared another request's answer
     * and made no provider call of its own, so it costs nothing.
     */
    private ChatResult from(GatewayResult result, String cacheStatus) {
        Completion c = result.completion();
        boolean shared = "coalesced".equals(cacheStatus);
        Usage usage = (c == null || shared) ? Usage.NONE : c.usage();
        return new ChatResult(result.text(), result.provider(), result.attempts(), result.failovers(), cacheStatus,
                c == null ? result.provider() : c.model(), usage, c == null ? "stop" : c.finishReason(),
                gateway.costUsd(result.provider(), usage));
    }

    /** A cache hit made no provider call, so attempts, failovers and tokens are 0. */
    private static ChatResult hit(GatewayResult result) {
        Completion c = result.completion();
        return new ChatResult(result.text(), result.provider(), 0, 0, "hit",
                c == null ? result.provider() : c.model(), Usage.NONE, c == null ? "stop" : c.finishReason());
    }
}
