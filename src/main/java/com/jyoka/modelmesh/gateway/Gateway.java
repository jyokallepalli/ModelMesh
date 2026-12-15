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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Orchestrates one request: ask the router for an ordered list of providers,
 * then try them in turn. Each provider gets its own timeout, retries and
 * circuit breaker (inside ResilientCaller). If a provider fails or its circuit
 * is open, the next one is tried, so one provider going down does not fail
 * the request as long as another one is healthy.
 *
 * Every provider tried is counted in the metrics as success, failure (retries
 * used up) or circuit_open (rejected by the breaker, including when the circuit
 * opened during the call).
 */
@Component
public class Gateway {
    private final Router router;
    private final ResilientCaller caller;
    private final CircuitBreakers breakers;
    private final Metrics metrics;

    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers) {
        this(router, caller, breakers, new Metrics());
    }

    @Autowired
    public Gateway(Router router, ResilientCaller caller, CircuitBreakers breakers, Metrics metrics) {
        this.router = router;
        this.caller = caller;
        this.breakers = breakers;
        this.metrics = metrics;
    }

    public GatewayResult handle(ChatRequest request, String routeBy) {
        List<Provider> candidates = router.candidates(routeBy);
        List<String> failures = new ArrayList<>();
        ProviderException lastRealFailure = null;

        for (int i = 0; i < candidates.size(); i++) {
            Provider provider = candidates.get(i);
            long start = System.nanoTime();
            try {
                CallResult result = caller.call(provider, request, breakers.forProvider(provider.name()));
                long ms = (System.nanoTime() - start) / 1_000_000;
                router.recordLatency(provider.name(), ms);
                metrics.providerCall(provider.name(), "success", ms);
                return new GatewayResult(result.text(), provider.name(), result.attempts(), i);
            } catch (CircuitOpenException e) {
                metrics.providerCall(provider.name(), "circuit_open", 0);
                failures.add(e.getMessage());
            } catch (ProviderException e) {
                metrics.providerCall(provider.name(), "failure", (System.nanoTime() - start) / 1_000_000);
                failures.add(e.getMessage());
                lastRealFailure = e;
            }
        }

        String message = "all providers failed: " + String.join("; ", failures);
        if (lastRealFailure == null) {
            throw new CircuitOpenException(message);
        }
        if (lastRealFailure instanceof ProviderTimeoutException) {
            throw new ProviderTimeoutException(message);
        }
        throw new ProviderException(message);
    }
}
