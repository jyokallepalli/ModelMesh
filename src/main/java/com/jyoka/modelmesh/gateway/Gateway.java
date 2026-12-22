package com.jyoka.modelmesh.gateway;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.experiment.Experiments;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.DeadlineExceededException;
import com.jyoka.modelmesh.provider.Completion;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderBusyException;
import com.jyoka.modelmesh.resilience.AdaptiveLimiter;
import com.jyoka.modelmesh.tracing.Span;
import com.jyoka.modelmesh.tracing.Tracer;
import com.jyoka.modelmesh.resilience.AdaptiveLimits;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.provider.StreamInterruptedException;
import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.resilience.CircuitBreaker;
import com.jyoka.modelmesh.resilience.CallResult;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.Deadline;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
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
 * used up), circuit_open (rejected by the breaker, including when the circuit
 * opened during the call), busy (the provider is at its concurrency limit) or
 * deadline (the client's time ran out during the call).
 *
 * A request can carry a deadline for the whole thing, retries and failover included. Each attempt
 * gets at most the time that is left, and when it is gone the request fails with a 504 at once
 * instead of trying the next provider. A deadline never counts against a circuit breaker.
 */
@Component
public class Gateway implements AutoCloseable {
    private final Router router;
    private final ResilientCaller caller;
    private final CircuitBreakers breakers;
    private final Metrics metrics;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Tracer tracer;
    private final ConcurrentHashMap<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    private volatile long hedgeDelayMs;
    private final long defaultDeadlineMs;
    private final long maxDeadlineMs;
    private final AdaptiveLimits adaptive;
    private final Experiments experiments;

    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers) {
        this(router, caller, breakers, new Metrics(), 0);
    }

    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics) {
        this(router, caller, breakers, metrics, 0);
    }

    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics,
                   long hedgeDelayMs) {
        this(router, caller, breakers, metrics, hedgeDelayMs, 0, 0);
    }

    /**
     * defaultDeadlineMs is the time limit for a request that does not ask for one (0 = none);
     * maxDeadlineMs is the longest limit anyone may ask for or get (0 = no ceiling).
     */
    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics,
                   long hedgeDelayMs, long defaultDeadlineMs, long maxDeadlineMs) {
        this(router, caller, breakers, metrics, hedgeDelayMs, defaultDeadlineMs, maxDeadlineMs,
                AdaptiveLimits.disabled());
    }

    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics,
                   long hedgeDelayMs, long defaultDeadlineMs, long maxDeadlineMs, AdaptiveLimits adaptive) {
        this(router, caller, breakers, metrics, hedgeDelayMs, defaultDeadlineMs, maxDeadlineMs, adaptive,
                Tracer.noop());
    }

    /**
     * adaptive: per-provider limits that learn from latency (see {@link AdaptiveLimiter}); may be disabled.
     * tracer: records a span for the routing decision and for every provider call (see the tracing package).
     */
    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics,
                   long hedgeDelayMs, long defaultDeadlineMs, long maxDeadlineMs,
                   AdaptiveLimits adaptive, Tracer tracer) {
        this(router, caller, breakers, metrics, hedgeDelayMs, defaultDeadlineMs, maxDeadlineMs, adaptive, tracer,
                Experiments.disabled());
    }

    /** experiments: the canary (a share of requests tries one provider first) and the shadow (a share is also sent to one in the background). */
    @Autowired
    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics,
                   @Value("${mesh.hedge.delay-ms:0}") long hedgeDelayMs,
                   @Value("${mesh.deadline.default-ms:0}") long defaultDeadlineMs,
                   @Value("${mesh.deadline.max-ms:0}") long maxDeadlineMs,
                   AdaptiveLimits adaptive, Tracer tracer, Experiments experiments) {
        this.experiments = experiments;
        this.tracer = tracer;
        this.adaptive = adaptive;
        this.router = router;
        this.caller = caller;
        this.breakers = breakers;
        this.metrics = metrics;
        this.hedgeDelayMs = Math.max(0, hedgeDelayMs);
        this.defaultDeadlineMs = Math.max(0, defaultDeadlineMs);
        this.maxDeadlineMs = Math.max(0, maxDeadlineMs);
        metrics.setConcurrencySource(this::concurrencyGauges);
    }

    /** provider -> {adaptive limit or -1 when off, calls in flight}, for the metrics. */
    private Map<String, double[]> concurrencyGauges() {
        Map<String, double[]> out = new LinkedHashMap<>();
        for (Provider p : router.providers()) {
            out.put(p.name(), new double[] {adaptiveLimit(p.name()), inFlight(p.name())});
        }
        return out;
    }

    /** The current adaptive concurrency limit of a provider, or -1 when adaptive limits are off. */
    public double adaptiveLimit(String provider) {
        AdaptiveLimiter limiter = adaptive.forProvider(provider);
        return limiter == null ? -1 : limiter.limit();
    }

    /** The adaptive limiter of a provider (null when adaptive limits are off), for the admin view. */
    public AdaptiveLimiter adaptiveLimiter(String provider) {
        return adaptive.forProvider(provider);
    }

    /** How many calls to this provider are in flight right now. */
    public int inFlight(String provider) {
        AtomicInteger n = inFlight.get(provider);
        return n == null ? 0 : n.get();
    }

    /** What a request cost, at the prices of the provider that answered. */
    public double costUsd(String provider, Usage usage) {
        Provider p = router.provider(provider);
        return p == null ? 0.0 : p.profile().costUsd(usage);
    }

    /** The time limit for a request: what it asked for, else the default, never above the ceiling. */
    Deadline deadlineFor(RouteOptions options) {
        long ms = options.timeoutMs() != null ? options.timeoutMs() : defaultDeadlineMs;
        if (maxDeadlineMs > 0 && (ms <= 0 || ms > maxDeadlineMs)) {
            ms = maxDeadlineMs;
        }
        return ms > 0 ? Deadline.after(ms) : Deadline.NONE;
    }

    private enum Refusal { NONE, BUSY, SHED }

    /**
     * Takes a slot for a call to this provider. BUSY: it has a fixed concurrency limit (its profile) and is full.
     * SHED: its adaptive limit says it is overloaded. Either way the provider must not be called.
     */
    private Refusal acquire(Provider provider) {
        AtomicInteger n = inFlight.computeIfAbsent(provider.name(), k -> new AtomicInteger());
        int max = provider.profile().maxConcurrent();
        if (max > 0 && n.incrementAndGet() > max) {
            n.decrementAndGet();
            return Refusal.BUSY;
        }
        if (max <= 0) {
            n.incrementAndGet();
        }
        AdaptiveLimiter limiter = adaptive.forProvider(provider.name());
        if (limiter != null && !limiter.tryAcquire()) {
            n.decrementAndGet();
            return Refusal.SHED;
        }
        return Refusal.NONE;
    }

    private ProviderBusyException refused(Provider provider, Refusal why) {
        if (why == Refusal.SHED) {
            metrics.providerCall(provider.name(), "shed", 0);
            return new ProviderBusyException(provider.name() + " is overloaded and shedding load (adaptive limit "
                    + (int) adaptiveLimit(provider.name()) + " concurrent calls)");
        }
        metrics.providerCall(provider.name(), "busy", 0);
        return new ProviderBusyException(provider.name() + " is at its limit of "
                + provider.profile().maxConcurrent() + " concurrent calls");
    }

    private void release(Provider provider) {
        inFlight.get(provider.name()).decrementAndGet();
    }

    public long hedgeDelayMs() {
        return hedgeDelayMs;
    }

    /** 0 turns hedging off. */
    public void setHedgeDelayMs(long ms) {
        this.hedgeDelayMs = Math.max(0, ms);
    }

    public GatewayResult handle(ChatRequest request, String routeBy) {
        return route(request, RouteOptions.of(routeBy));
    }

    /**
     * The full routing: capability and policy filtering, then the strategy, then failover, all
     * within the request's deadline.
     */
    public GatewayResult route(ChatRequest request, RouteOptions options) {
        Span span = tracer.startChild("gateway.route", Span.Kind.INTERNAL);
        try (Tracer.Scope ignored = tracer.open(span)) {
            long start = System.nanoTime();
            GatewayResult result = routeTraced(request, options);
            span.attr("mesh.provider", result.provider()).attr("mesh.failovers", result.failovers());
            shadow(request, options, result, (System.nanoTime() - start) / 1_000_000);
            return result;
        } catch (RuntimeException e) {
            span.error(e.getMessage());
            throw e;
        } finally {
            span.end();
        }
    }

    /** Hands a finished answer to the shadow experiment, which decides whether to repeat the request in the background. */
    private void shadow(ChatRequest request, RouteOptions options, GatewayResult result, long ms) {
        Usage usage = result.completion() == null || result.completion().usage() == null ? Usage.NONE
                : result.completion().usage();
        experiments.maybeShadow(request, options.tenant(), options.requires(), result.provider(), result.text(), usage, ms,
                costUsd(result.provider(), usage));
    }

    private GatewayResult routeTraced(ChatRequest request, RouteOptions options) {
        Deadline deadline = deadlineFor(options);
        List<Provider> candidates = experiments.applyCanary(
                router.candidates(options, Usage.estimateTokens(request.prompt())), options.tenant(), request.prompt());
        Tracer.current().attr("mesh.candidates", candidates.stream().map(Provider::name)
                .collect(java.util.stream.Collectors.joining(",")));
        Failures failures = new Failures();
        int next = 0;

        long hedgeMs = hedgeDelayMs;
        if (hedgeMs > 0 && candidates.size() > 1) {
            GatewayResult hedged = hedgedPair(candidates.get(0), candidates.get(1), request, hedgeMs, failures,
                    deadline);
            if (hedged != null) {
                return hedged;
            }
            next = 2;
        }

        for (int i = next; i < candidates.size(); i++) {
            deadline.check("before trying " + candidates.get(i).name());
            try {
                return callProvider(candidates.get(i), request, i, deadline);
            } catch (DeadlineExceededException e) {
                throw e;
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
                                     long hedgeMs, Failures failures, Deadline deadline) {
        CompletableFuture<GatewayResult> primary =
                CompletableFuture.supplyAsync(tracer.propagate(() -> callProvider(first, request, 0, deadline)), executor);
        try {
            return primary.get(hedgeMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            // fall through: hedge
        } catch (ExecutionException e) {
            // the first provider failed fast: plain failover to the second
            if (e.getCause() instanceof DeadlineExceededException de) {
                throw de;
            }
            failures.add(e.getCause());
            try {
                deadline.check("before trying " + second.name());
                return callProvider(second, request, 1, deadline);
            } catch (DeadlineExceededException de) {
                throw de;
            } catch (ProviderException e2) {
                failures.add(e2);
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException("request interrupted");
        }

        metrics.hedgeFired();
        Tracer.current().attr("mesh.hedged", true);
        CompletableFuture<GatewayResult> hedge = CompletableFuture.supplyAsync(
                tracer.propagate(() -> callProvider(second, request, 0, deadline)), executor);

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

    private GatewayResult callProvider(Provider provider, ChatRequest request, int failoversSoFar,
                                       Deadline deadline) {
        Span span = tracer.startChild("provider.call " + provider.name(), Span.Kind.CLIENT)
                .attr("mesh.provider", provider.name()).attr("mesh.model", provider.model());
        try (Tracer.Scope ignored = tracer.open(span)) {
            GatewayResult result = callProviderUntraced(provider, request, failoversSoFar, deadline);
            span.attr("mesh.outcome", "success").attr("mesh.attempts", result.attempts());
            if (result.completion() != null && result.completion().usage() != null) {
                span.attr("mesh.tokens.input", result.completion().usage().inputTokens())
                        .attr("mesh.tokens.output", result.completion().usage().outputTokens());
            }
            return result;
        } catch (RuntimeException e) {
            traceFailure(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    /** What happened to a provider call, in one word, on its span. Refusals are not errors: another provider is tried. */
    private static void traceFailure(Span span, RuntimeException e) {
        if (e instanceof ProviderBusyException) {
            span.attr("mesh.outcome", e.getMessage() != null && e.getMessage().contains("shedding") ? "shed" : "busy");
        } else if (e instanceof CircuitOpenException) {
            span.attr("mesh.outcome", "circuit_open");
        } else if (e instanceof DeadlineExceededException) {
            span.attr("mesh.outcome", "deadline").error(e.getMessage());
        } else if (e instanceof ProviderTimeoutException) {
            span.attr("mesh.outcome", "timeout").error(e.getMessage());
        } else {
            span.attr("mesh.outcome", "failure").error(e.getMessage());
        }
    }

    private GatewayResult callProviderUntraced(Provider provider, ChatRequest request, int failoversSoFar,
                                               Deadline deadline) {
        Refusal refusal = acquire(provider);
        if (refusal != Refusal.NONE) {
            throw refused(provider, refusal);
        }
        AdaptiveLimiter limiter = adaptive.forProvider(provider.name());
        boolean learned = false;
        long start = System.nanoTime();
        try {
            CallResult result = caller.call(provider, request, breakers.forProvider(provider.name()), deadline);
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (limiter != null) {
                learned = true;
                if (result.attempts() == 1) {
                    limiter.onSuccess(ms); // a retried call's time includes backoff, so it says nothing about load
                } else {
                    limiter.release();
                }
            }
            router.recordLatency(provider.name(), ms);
            metrics.providerCall(provider.name(), "success", ms);
            return new GatewayResult(result.text(), provider.name(), result.attempts(), failoversSoFar,
                    result.completion());
        } catch (DeadlineExceededException e) {
            metrics.providerCall(provider.name(), "deadline", (System.nanoTime() - start) / 1_000_000);
            throw e;
        } catch (CircuitOpenException e) {
            metrics.providerCall(provider.name(), "circuit_open", 0);
            throw e;
        } catch (ProviderTimeoutException e) {
            metrics.providerCall(provider.name(), "failure", (System.nanoTime() - start) / 1_000_000);
            if (limiter != null && !learned) {
                learned = true;
                limiter.onOverload();
            }
            throw e;
        } catch (ProviderException e) {
            metrics.providerCall(provider.name(), "failure", (System.nanoTime() - start) / 1_000_000);
            throw e;
        } finally {
            if (limiter != null && !learned) {
                limiter.release();
            }
            release(provider);
        }
    }

    /**
     * Streams an answer. Providers are tried in the router's order, as for {@link #handle}, with
     * one attempt each (no retries, no hedging: a retry would add delay before the first word).
     * If a provider fails or is slow before it has sent anything, the next one is tried and the
     * client never sees the failure. Once a provider has sent its first piece the client has part
     * of an answer, so a later failure ends the stream with a {@link StreamInterruptedException}
     * instead of switching provider.
     *
     * "Slow" means no new piece for mesh.resilience.timeout-ms, both before the first piece and
     * between pieces. The circuit breaker and the metrics see each provider just as for normal calls.
     */
    public GatewayResult stream(ChatRequest request, String routeBy, StreamSink sink) {
        return routeStream(request, RouteOptions.of(routeBy), sink);
    }

    /**
     * Streaming with the same filtering and deadline as {@link #route}. The deadline covers the
     * whole stream: if it runs out before the first piece the request fails with a 504, and if it
     * runs out mid-stream the stream is interrupted.
     */
    public GatewayResult routeStream(ChatRequest request, RouteOptions options, StreamSink sink) {
        Span span = tracer.startChild("gateway.route_stream", Span.Kind.INTERNAL);
        try (Tracer.Scope ignored = tracer.open(span)) {
            GatewayResult result = routeStreamTraced(request, options, sink);
            span.attr("mesh.provider", result.provider()).attr("mesh.failovers", result.failovers());
            return result;
        } catch (RuntimeException e) {
            span.error(e.getMessage());
            throw e;
        } finally {
            span.end();
        }
    }

    private GatewayResult routeStreamTraced(ChatRequest request, RouteOptions options, StreamSink sink) {
        Deadline deadline = deadlineFor(options);
        List<Provider> candidates = router.candidates(options, Usage.estimateTokens(request.prompt()));
        Failures failures = new Failures();
        for (int i = 0; i < candidates.size(); i++) {
            deadline.check("before trying " + candidates.get(i).name());
            try {
                return streamFrom(candidates.get(i), request, i, sink, deadline);
            } catch (StreamInterruptedException e) {
                throw e;
            } catch (DeadlineExceededException e) {
                throw e;
            } catch (ProviderException e) {
                failures.add(e);
            }
        }
        throw failures.toException();
    }

    private GatewayResult streamFrom(Provider provider, ChatRequest request, int failoversSoFar, StreamSink sink,
                                     Deadline deadline) {
        Span span = tracer.startChild("provider.stream " + provider.name(), Span.Kind.CLIENT)
                .attr("mesh.provider", provider.name()).attr("mesh.model", provider.model());
        try (Tracer.Scope ignored = tracer.open(span)) {
            GatewayResult result = streamFromUntraced(provider, request, failoversSoFar, sink, deadline);
            span.attr("mesh.outcome", "success");
            if (result.completion() != null && result.completion().usage() != null) {
                span.attr("mesh.tokens.input", result.completion().usage().inputTokens())
                        .attr("mesh.tokens.output", result.completion().usage().outputTokens());
            }
            return result;
        } catch (StreamInterruptedException e) {
            span.attr("mesh.outcome", "interrupted").error(e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            traceFailure(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    private GatewayResult streamFromUntraced(Provider provider, ChatRequest request, int failoversSoFar,
                                             StreamSink sink, Deadline deadline) {
        CircuitBreaker breaker = breakers.forProvider(provider.name());
        if (!breaker.allowRequest()) {
            metrics.providerCall(provider.name(), "circuit_open", 0);
            throw new CircuitOpenException(provider.name() + " circuit is open");
        }
        Refusal refusal = acquire(provider);
        if (refusal != Refusal.NONE) {
            throw refused(provider, refusal);
        }
        try {
            return streamAcquired(provider, request, failoversSoFar, sink, deadline, breaker);
        } finally {
            AdaptiveLimiter limiter = adaptive.forProvider(provider.name());
            if (limiter != null) {
                limiter.release(); // a stream takes a slot but its long, variable length says nothing about load
            }
            release(provider);
        }
    }

    private GatewayResult streamAcquired(Provider provider, ChatRequest request, int failoversSoFar,
                                         StreamSink sink, Deadline deadline, CircuitBreaker breaker) {

        long start = System.nanoTime();
        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicLong lastActivity = new AtomicLong(start);
        Consumer<String> onDelta = text -> {
            if (cancelled.get()) {
                throw new ProviderException(provider.name() + " stream was cancelled");
            }
            if (started.compareAndSet(false, true)) {
                sink.start(provider.name(), provider.model());
            }
            lastActivity.set(System.nanoTime());
            sink.delta(text);
        };

        Future<Completion> future = executor.submit(() -> provider.stream(request, onDelta));
        long idleLimitNanos = TimeUnit.MILLISECONDS.toNanos(caller.timeoutMs());
        long pollMs = Math.max(1, Math.min(25, caller.timeoutMs() / 4));
        try {
            while (true) {
                try {
                    Completion completion = future.get(pollMs, TimeUnit.MILLISECONDS);
                    long ms = (System.nanoTime() - start) / 1_000_000;
                    breaker.recordSuccess();
                    router.recordLatency(provider.name(), ms);
                    metrics.providerCall(provider.name(), "success", ms);
                    return new GatewayResult(completion.text(), provider.name(), 1, failoversSoFar, completion);
                } catch (TimeoutException stillRunning) {
                    if (deadline.expired()) {
                        cancelled.set(true);
                        future.cancel(true);
                        metrics.providerCall(provider.name(), "deadline", (System.nanoTime() - start) / 1_000_000);
                        DeadlineExceededException late = deadline.exceeded("while streaming from " + provider.name());
                        if (started.get()) {
                            throw new StreamInterruptedException(late.getMessage());
                        }
                        throw late;
                    }
                    if (System.nanoTime() - lastActivity.get() > idleLimitNanos) {
                        cancelled.set(true);
                        future.cancel(true);
                        throw failedStream(provider, started.get(), start, breaker,
                                new ProviderTimeoutException(provider.name() + " timed out after "
                                        + caller.timeoutMs() + " ms without sending anything new"));
                    }
                }
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            ProviderException failure = cause instanceof ProviderException pe ? pe
                    : new ProviderException(provider.name() + " error: " + cause);
            throw failedStream(provider, started.get(), start, breaker, failure);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelled.set(true);
            future.cancel(true);
            throw new ProviderException("request interrupted");
        }
    }

    /** Records the failure and returns what to throw: a plain failure (can fail over) or an interrupted stream (cannot). */
    private ProviderException failedStream(Provider provider, boolean started, long startNanos,
                                           CircuitBreaker breaker, ProviderException failure) {
        breaker.recordFailure();
        metrics.providerCall(provider.name(), "failure", (System.nanoTime() - startNanos) / 1_000_000);
        if (started) {
            return new StreamInterruptedException(failure.getMessage());
        }
        return failure;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** Collects what went wrong so the final error says why every provider failed. */
    private static final class Failures {
        private final List<String> messages = new ArrayList<>();
        private ProviderException lastReal;
        private boolean sawBusy;

        synchronized void add(Throwable error) {
            Throwable t = error;
            if (t instanceof CompletionException && t.getCause() != null) {
                t = t.getCause();
            }
            messages.add(t.getMessage());
            if (t instanceof ProviderBusyException) {
                sawBusy = true;
            }
            if (t instanceof ProviderException pe && !(t instanceof CircuitOpenException)) {
                lastReal = pe;
            }
        }

        synchronized ProviderException toException() {
            String message = "all providers failed: " + String.join("; ", messages);
            if (lastReal == null) {
                // nothing was really tried: providers were skipped. If any was full or shedding load the
                // client should be told to come back shortly (503 + Retry-After), not that a circuit is open.
                return sawBusy ? new ProviderBusyException(message) : new CircuitOpenException(message);
            }
            if (lastReal instanceof ProviderTimeoutException) {
                return new ProviderTimeoutException(message);
            }
            return new ProviderException(message);
        }
    }
}
