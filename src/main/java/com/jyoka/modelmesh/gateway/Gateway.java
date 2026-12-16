package com.jyoka.modelmesh.gateway;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.resilience.CallResult;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Orchestrates one request: ask the router for an ordered list of providers,
 * then try them in turn. Each provider gets its own timeout, retries and
 * circuit breaker (inside ResilientCaller). If a provider fails or its circuit
 * is open, the next one is tried, so one provider going down does not fail
 * the request as long as another one is healthy.
 *
 * Hedging (off when hedge delay is 0): if the preferred provider has not
 * answered within the hedge delay, the same request is also sent to the second
 * provider and whichever answers first wins. This cuts tail latency when a
 * provider is occasionally slow, at the price of some duplicate calls. The
 * slower call is allowed to finish (it is not cancelled) so that circuit
 * breakers and latency averages stay accurate.
 *
 * Every provider tried is counted in the metrics as success, failure (retries
 * used up) or circuit_open (rejected by the breaker, including when the circuit
 * opened during the call).
 */
@Component
public class Gateway implements AutoCloseable {
    private final Router router;
    private final ResilientCaller caller;
    private final CircuitBreakers breakers;
    private final Metrics metrics;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile long hedgeDelayMs;

    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers) {
        this(router, caller, breakers, new Metrics(), 0);
    }

    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics) {
        this(router, caller, breakers, metrics, 0);
    }

    @Autowired
    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics,
                   @Value("${mesh.hedge.delay-ms:0}") long hedgeDelayMs) {
        this.router = router;
        this.caller = caller;
        this.breakers = breakers;
        this.metrics = metrics;
        this.hedgeDelayMs = Math.max(0, hedgeDelayMs);
    }

    public long hedgeDelayMs() {
        return hedgeDelayMs;
    }

    /** 0 turns hedging off. */
    public void setHedgeDelayMs(long ms) {
        this.hedgeDelayMs = Math.max(0, ms);
    }

    public GatewayResult handle(ChatRequest request, String routeBy) {
        List<Provider> candidates = router.candidates(routeBy);
        Failures failures = new Failures();
        int next = 0;

        long hedgeMs = hedgeDelayMs;
        if (hedgeMs > 0 && candidates.size() > 1) {
            GatewayResult hedged = hedgedPair(candidates.get(0), candidates.get(1), request, hedgeMs, failures);
            if (hedged != null) {
                return hedged;
            }
            next = 2;
        }

        for (int i = next; i < candidates.size(); i++) {
            try {
                return callProvider(candidates.get(i), request, i);
            } catch (ProviderException e) {
                failures.add(e);
            }
        }
        throw failures.toException();
    }

    /**
     * Asks the preferred provider; if it is slow, also asks the second one.
     * Returns null when both failed (the caller carries on with the remaining providers).
     */
    private GatewayResult hedgedPair(Provider first, Provider second, ChatRequest request,
                                     long hedgeMs, Failures failures) {
        CompletableFuture<GatewayResult> primary =
                CompletableFuture.supplyAsync(() -> callProvider(first, request, 0), executor);
        try {
            return primary.get(hedgeMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            // fall through: hedge
        } catch (ExecutionException e) {
            // the first provider failed fast: plain failover to the second
            failures.add(e.getCause());
            try {
                return callProvider(second, request, 1);
            } catch (ProviderException e2) {
                failures.add(e2);
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException("request interrupted");
        }

        metrics.hedgeFired();
        CompletableFuture<GatewayResult> hedge =
                CompletableFuture.supplyAsync(() -> callProvider(second, request, 0), executor);

        CompletableFuture<GatewayResult> winner = new CompletableFuture<>();
        AtomicInteger failed = new AtomicInteger();
        java.util.function.BiConsumer<GatewayResult, Throwable> done = (result, error) -> {
            if (error == null) {
                winner.complete(result);
            } else {
                failures.add(error);
                if (failed.incrementAndGet() == 2) {
                    winner.complete(null);
                }
            }
        };
        primary.whenComplete(done);
        hedge.whenComplete(done);

        try {
            GatewayResult result = winner.get();
            if (result != null && result.provider().equals(second.name())) {
                metrics.hedgeWon();
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException("request interrupted");
        } catch (ExecutionException e) {
            throw new ProviderException("hedged request failed: " + e.getCause());
        }
    }

    private GatewayResult callProvider(Provider provider, ChatRequest request, int failoversSoFar) {
        long start = System.nanoTime();
        try {
            CallResult result = caller.call(provider, request, breakers.forProvider(provider.name()));
            long ms = (System.nanoTime() - start) / 1_000_000;
            router.recordLatency(provider.name(), ms);
            metrics.providerCall(provider.name(), "success", ms);
            return new GatewayResult(result.text(), provider.name(), result.attempts(), failoversSoFar);
        } catch (CircuitOpenException e) {
            metrics.providerCall(provider.name(), "circuit_open", 0);
            throw e;
        } catch (ProviderException e) {
            metrics.providerCall(provider.name(), "failure", (System.nanoTime() - start) / 1_000_000);
            throw e;
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** Collects what went wrong so the final error says why every provider failed. */
    private static final class Failures {
        private final List<String> messages = new ArrayList<>();
        private ProviderException lastReal;

        synchronized void add(Throwable error) {
            Throwable t = error;
            if (t instanceof CompletionException && t.getCause() != null) {
                t = t.getCause();
            }
            messages.add(t.getMessage());
            if (t instanceof ProviderException pe && !(t instanceof CircuitOpenException)) {
                lastReal = pe;
            }
        }

        synchronized ProviderException toException() {
            String message = "all providers failed: " + String.join("; ", messages);
            if (lastReal == null) {
                return new CircuitOpenException(message);
            }
            if (lastReal instanceof ProviderTimeoutException) {
                return new ProviderTimeoutException(message);
            }
            return new ProviderException(message);
        }
    }
}
