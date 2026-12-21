package com.jyoka.modelmesh.gateway;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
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
 * Only successful answers are cached. A request with Cache-Control: no-cache
 * skips steps 2 and 3 but still stores its fresh answer. Every request is
 * counted in the metrics, with its outcome and (for successes) its latency.
 */
@Component
public class ChatService {

    /** cache is one of: hit, miss, coalesced, bypass. */
    public record ChatResult(String text, String provider, int attempts, int failovers, String cache) {}

    private final RateLimiter rateLimiter;
    private final ResponseCache cache;
    private final Gateway gateway;
    private final Metrics metrics;
    private final ConcurrentHashMap<String, CompletableFuture<GatewayResult>> inFlight =
            new ConcurrentHashMap<>();

    public ChatService(RateLimiter rateLimiter, ResponseCache cache, Gateway gateway) {
        this(rateLimiter, cache, gateway, new Metrics());
    }

    @Autowired
    public ChatService(RateLimiter rateLimiter, ResponseCache cache, Gateway gateway, Metrics metrics) {
        this.rateLimiter = rateLimiter;
        this.cache = cache;
        this.gateway = gateway;
        this.metrics = metrics;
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
        long start = System.nanoTime();
        if (tenant != null) {
            metrics.tenantRequest(tenant);
        }
        try {
            ChatResult result = process(request, routeBy, bypassCache, tenant);
            metrics.requestSucceeded(result.cache(), result.provider(), result.attempts(),
                    result.failovers(), (System.nanoTime() - start) / 1_000_000);
            return result;
        } catch (RuntimeException e) {
            metrics.requestFailed(outcomeOf(e));
            throw e;
        }
    }

    private ChatResult process(ChatRequest request, String routeBy, boolean bypassCache, String tenant) {
        rateLimiter.check(tenant != null ? "tenant:" + tenant : request.clientId());
        String key = ResponseCache.keyFor(tenant, request.prompt());

        if (bypassCache) {
            GatewayResult fresh = gateway.handle(request, routeBy);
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
            GatewayResult result = gateway.handle(request, routeBy);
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
        if (e instanceof ProviderTimeoutException) {
            return "timeout";
        }
        if (e instanceof CircuitOpenException) {
            return "circuit_open";
        }
        if (e instanceof ProviderException) {
            return "provider_error";
        }
        return "error";
    }

    private static ChatResult from(GatewayResult result, String cacheStatus) {
        return new ChatResult(result.text(), result.provider(), result.attempts(),
                result.failovers(), cacheStatus);
    }

    /** A cache hit made no provider call, so attempts and failovers are 0. */
    private static ChatResult hit(GatewayResult result) {
        return new ChatResult(result.text(), result.provider(), 0, 0, "hit");
    }
}
