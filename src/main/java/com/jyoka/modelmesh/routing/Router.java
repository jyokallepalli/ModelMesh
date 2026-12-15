package com.jyoka.modelmesh.routing;

import com.jyoka.modelmesh.provider.Provider;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Picks which provider serves a request.
 *
 * Strategies: ROUND_ROBIN, LOWEST_COST, LOWEST_LATENCY. LOWEST_LATENCY uses an
 * exponentially weighted moving average (EWMA) of observed latency per provider.
 * A provider with no observations counts as 0 ms, so each one is tried once
 * before the fastest wins.
 *
 * A request can override the default strategy with routeBy = "cost" or "latency".
 *
 * candidates() returns the preferred provider first, then the others from
 * fastest to slowest, which is the order the gateway fails over in.
 */
@Component
public class Router {
    private static final double ALPHA = 0.2;

    private final List<Provider> providers;
    private final Strategy defaultStrategy;
    private final AtomicInteger counter = new AtomicInteger();
    private final ConcurrentHashMap<String, Double> latencyEwma = new ConcurrentHashMap<>();

    public Router(List<Provider> providers,
                  @Value("${mesh.routing.strategy:round-robin}") String strategy) {
        if (providers.isEmpty()) {
            throw new IllegalArgumentException("at least one provider is required");
        }
        this.providers = providers.stream().sorted(Comparator.comparing(Provider::name)).toList();
        this.defaultStrategy = Strategy.parse(strategy, Strategy.ROUND_ROBIN);
    }

    public Provider choose(String routeBy) {
        Strategy strategy = switch (routeBy == null ? "" : routeBy.trim().toLowerCase(Locale.ROOT)) {
            case "cost" -> Strategy.LOWEST_COST;
            case "latency" -> Strategy.LOWEST_LATENCY;
            default -> defaultStrategy;
        };
        return switch (strategy) {
            case ROUND_ROBIN -> providers.get(Math.floorMod(counter.getAndIncrement(), providers.size()));
            case LOWEST_COST -> providers.stream()
                    .min(Comparator.comparingDouble(Provider::costPerRequest))
                    .orElseThrow();
            case LOWEST_LATENCY -> providers.stream()
                    .min(Comparator.comparingDouble(p -> latencyEwma(p.name())))
                    .orElseThrow();
        };
    }

    /** Preferred provider first, then the rest by observed latency (fastest first). */
    public List<Provider> candidates(String routeBy) {
        Provider first = choose(routeBy);
        List<Provider> ordered = new ArrayList<>();
        ordered.add(first);
        providers.stream()
                .filter(p -> !p.name().equals(first.name()))
                .sorted(Comparator.comparingDouble(p -> latencyEwma(p.name())))
                .forEach(ordered::add);
        return ordered;
    }

    public List<Provider> providers() {
        return providers;
    }

    public void recordLatency(String providerName, long latencyMs) {
        latencyEwma.merge(providerName, (double) latencyMs,
                (old, sample) -> ALPHA * sample + (1 - ALPHA) * old);
    }

    public double latencyEwma(String providerName) {
        return latencyEwma.getOrDefault(providerName, 0.0);
    }
}
