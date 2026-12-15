package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fake provider so the gateway runs and is testable with no API key.
 * Latency and failure rate are configurable (mesh.mock.* properties).
 */
@Component
public class MockProvider implements Provider {
    private final String name;
    private final long latencyMs;
    private final double failureRate;

    public MockProvider(@Value("${mesh.mock.name:mock-a}") String name,
                        @Value("${mesh.mock.latency-ms:50}") long latencyMs,
                        @Value("${mesh.mock.failure-rate:0.0}") double failureRate) {
        this.name = name;
        this.latencyMs = latencyMs;
        this.failureRate = failureRate;
    }

    @Override
    public String name() {
        return name;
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
