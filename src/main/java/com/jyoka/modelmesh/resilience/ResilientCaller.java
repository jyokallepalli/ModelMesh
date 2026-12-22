package com.jyoka.modelmesh.resilience;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.Completion;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Calls one provider with a per-attempt timeout and retries failures with
 * exponential backoff plus jitter. If a circuit breaker is given, it is
 * consulted before every attempt and fed the result of every attempt, so a
 * provider that keeps failing stops being retried as soon as its circuit opens.
 *
 * Backoff before retry n is cap/2 + random(0, cap/2), where
 * cap = min(maxBackoffMs, initialBackoffMs * 2^(n-1)).
 */
@Component
public class ResilientCaller implements AutoCloseable {
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final long timeoutMs;
    private final int maxAttempts;
    private final long initialBackoffMs;
    private final long maxBackoffMs;

    public ResilientCaller(@Value("${mesh.resilience.timeout-ms:1000}") long timeoutMs,
                           @Value("${mesh.resilience.max-attempts:3}") int maxAttempts,
                           @Value("${mesh.resilience.initial-backoff-ms:100}") long initialBackoffMs,
                           @Value("${mesh.resilience.max-backoff-ms:2000}") long maxBackoffMs) {
        this.timeoutMs = timeoutMs;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.initialBackoffMs = initialBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
    }

    public CallResult call(Provider provider, ChatRequest request) {
        return call(provider, request, null);
    }

    public CallResult call(Provider provider, ChatRequest request, CircuitBreaker breaker) {
        ProviderException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (breaker != null && !breaker.allowRequest()) {
                throw new CircuitOpenException(provider.name() + " circuit is open");
            }
            try {
                Completion completion = callOnce(provider, request);
                if (breaker != null) {
                    breaker.recordSuccess();
                }
                return new CallResult(completion.text(), attempt, completion);
            } catch (ProviderException e) {
                if (breaker != null) {
                    breaker.recordFailure();
                }
                last = e;
                if (attempt < maxAttempts) {
                    backoff(attempt);
                }
            }
        }
        String message = provider.name() + " failed after " + maxAttempts
                + " attempts: " + last.getMessage();
        if (last instanceof ProviderTimeoutException) {
            throw new ProviderTimeoutException(message);
        }
        throw new ProviderException(message);
    }

    /** The time one attempt may take (and, for streams, the longest pause between two pieces). */
    public long timeoutMs() {
        return timeoutMs;
    }

    private Completion callOnce(Provider provider, ChatRequest request) {
        Future<Completion> future = executor.submit(() -> provider.complete(request));
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new ProviderTimeoutException(
                    provider.name() + " timed out after " + timeoutMs + " ms");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ProviderException pe) {
                throw pe;
            }
            throw new ProviderException(provider.name() + " error: " + e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new ProviderException(provider.name() + " call interrupted");
        }
    }

    private void backoff(int attempt) {
        long cap = Math.min(maxBackoffMs, initialBackoffMs << Math.min(attempt - 1, 20));
        long half = cap / 2;
        long delay = half + (half > 0 ? ThreadLocalRandom.current().nextLong(half + 1) : 0);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
