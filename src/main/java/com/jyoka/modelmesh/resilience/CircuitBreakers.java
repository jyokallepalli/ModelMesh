package com.jyoka.modelmesh.resilience;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** One circuit breaker per provider, created on first use. */
@Component
public class CircuitBreakers {
    private final ConcurrentHashMap<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final int failureThreshold;
    private final long openMs;

    public CircuitBreakers(@Value("${mesh.breaker.failure-threshold:5}") int failureThreshold,
                           @Value("${mesh.breaker.open-ms:5000}") long openMs) {
        this.failureThreshold = failureThreshold;
        this.openMs = openMs;
    }

    public CircuitBreaker forProvider(String providerName) {
        return breakers.computeIfAbsent(providerName,
                name -> new CircuitBreaker(failureThreshold, openMs));
    }

    public CircuitBreaker.State stateOf(String providerName) {
        return forProvider(providerName).state();
    }

    public Map<String, CircuitBreaker.State> states() {
        Map<String, CircuitBreaker.State> out = new java.util.TreeMap<>();
        breakers.forEach((name, breaker) -> out.put(name, breaker.state()));
        return out;
    }
}
