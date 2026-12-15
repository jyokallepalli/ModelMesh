package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Fake provider so the gateway runs and is testable with no API key.
 * Latency, failure rate and cost are configurable. The failure rate can be
 * changed while running (see AdminController) to simulate an outage.
 * Instances are created in {@link ProvidersConfig}.
 */
public class MockProvider implements Provider {
    private final String name;
    private final long latencyMs;
    private volatile double failureRate;
    private final double cost;

    public MockProvider(String name, long latencyMs, double failureRate) {
        this(name, latencyMs, failureRate, 1.0);
    }

    public MockProvider(String name, long latencyMs, double failureRate, double cost) {
        this.name = name;
        this.latencyMs = latencyMs;
        this.failureRate = failureRate;
        this.cost = cost;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public double costPerRequest() {
        return cost;
    }

    public double failureRate() {
        return failureRate;
    }

    public void setFailureRate(double failureRate) {
        this.failureRate = failureRate;
    }

    @Override
    public String chat(ChatRequest request) {
        try {
            Thread.sleep(latencyMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(name + " interrupted");
        }
        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            throw new ProviderException(name + " failed");
        }
        return "[" + name + "] echo: " + request.prompt();
    }
}
