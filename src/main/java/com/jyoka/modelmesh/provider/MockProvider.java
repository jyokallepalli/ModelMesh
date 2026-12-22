package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Fake provider so the gateway runs and is testable with no API key.
 * Latency, failure rate and cost are configurable. The failure rate can be
 * changed while running (see AdminController) to simulate an outage; a slow
 * tail can be added the same way (see ChaosController).
 * Instances are created in {@link ProvidersConfig}.
 */
public class MockProvider implements Provider {
    private final String name;
    private final long latencyMs;
    private volatile double failureRate;
    private volatile double slowRate;
    private volatile long slowMs;
    private final double cost;
    private volatile long chunkDelayMs = 15;
    private volatile int cutStreamAfter = -1;
    private volatile int capacity;
    private final AtomicInteger active = new AtomicInteger();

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

    /** With probability {@code rate}, a call takes {@code ms} instead of the normal latency (a slow tail). */
    public void setSlowTail(double rate, long ms) {
        this.slowMs = ms;
        this.slowRate = rate;
    }

    public double slowRate() {
        return slowRate;
    }

    public long slowMs() {
        return slowMs;
    }

    private volatile ProviderProfile profile = ProviderProfile.DEFAULT;

    @Override
    public ProviderProfile profile() {
        return profile;
    }

    public void setProfile(ProviderProfile profile) {
        this.profile = profile;
    }

    @Override
    public String model() {
        return "mock";
    }

    /** Pause between the pieces of a streamed answer. */
    public void setChunkDelayMs(long ms) {
        this.chunkDelayMs = Math.max(0, ms);
    }

    public long chunkDelayMs() {
        return chunkDelayMs;
    }

    /**
     * Makes streamed answers fail after this many pieces have been sent (a provider that dies
     * half way through an answer). A negative number turns it off.
     */
    public void setCutStreamAfter(int pieces) {
        this.cutStreamAfter = pieces;
    }

    public int cutStreamAfter() {
        return cutStreamAfter;
    }

    /**
     * Gives the provider a limited capacity, like a real model server: up to this many calls run at full speed,
     * and beyond that every call slows down in proportion (30 calls on a capacity of 10 take three times as long).
     * It is what makes overload visible with a mock: the more that arrives, the slower all of it gets.
     * 0 means unlimited, which is the default.
     */
    public void setCapacity(int capacity) {
        this.capacity = Math.max(0, capacity);
    }

    public int capacity() {
        return capacity;
    }

    @Override
    public String chat(ChatRequest request) {
        waitAndMaybeFail();
        return answer(request);
    }

    /**
     * The first piece comes after the normal latency (like a real model's time to first token),
     * then one piece every chunkDelayMs. Failing outright happens before any piece is sent, so
     * the gateway can fail over; a cut stream fails after some pieces were sent, so it cannot.
     */
    @Override
    public Completion stream(ChatRequest request, Consumer<String> onDelta) {
        waitAndMaybeFail();
        String text = answer(request);
        List<String> chunks = Completion.chunks(text);
        for (int i = 0; i < chunks.size(); i++) {
            if (cutStreamAfter >= 0 && i >= cutStreamAfter) {
                throw new ProviderException(name + " stream was cut");
            }
            if (i > 0) {
                pause(chunkDelayMs);
            }
            onDelta.accept(chunks.get(i));
        }
        return new Completion(text, model(),
                new Usage(Usage.estimateTokens(request.prompt()), Usage.estimateTokens(text), true),
                FinishReason.STOP);
    }

    private String answer(ChatRequest request) {
        return "[" + name + "] echo: " + request.prompt();
    }

    private void waitAndMaybeFail() {
        long sleepMs = latencyMs;
        if (slowRate > 0 && ThreadLocalRandom.current().nextDouble() < slowRate) {
            sleepMs = slowMs;
        }
        int limit = capacity;
        int running = active.incrementAndGet();
        try {
            if (limit > 0 && running > limit) {
                sleepMs = Math.round(sleepMs * (double) running / limit);
            }
            pause(sleepMs);
        } finally {
            active.decrementAndGet();
        }
        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            throw new ProviderException(name + " failed");
        }
    }

    private void pause(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(name + " interrupted");
        }
    }
}
