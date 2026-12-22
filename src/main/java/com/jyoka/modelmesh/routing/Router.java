package com.jyoka.modelmesh.routing;

import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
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
 *
 * Before the strategy runs, providers that cannot serve the request are left out: a provider that
 * is switched off, not open to the caller's tenant, missing a required capability, too small for the
 * prompt, or too expensive for the request's budget. Among the rest, only those with the lowest
 * priority number compete for first place (the others are fallbacks, tried in order of priority and
 * then speed). If nobody is left, NoCapableProviderException says why each provider was excluded.
 */
@Component
public class Router {
    private static final double ALPHA = 0.2;

    private final List<Provider> providers;
    private final Strategy defaultStrategy;
    private final AtomicInteger counter = new AtomicInteger();
    private final ConcurrentHashMap<String, Double> latencyEwma = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> disabled = new ConcurrentHashMap<>();
    private final int assumedOutputTokens;

    public Router(List<Provider> providers, String strategy) {
        this(providers, strategy, 256);
    }

    /**
     * assumedOutputTokens is how long an answer is guessed to be when a cost is estimated before the
     * call (the real length is only known afterwards).
     */
    @Autowired
    public Router(List<Provider> providers,
                  @Value("${mesh.routing.strategy:round-robin}") String strategy,
                  @Value("${mesh.routing.assumed-output-tokens:256}") int assumedOutputTokens) {
        this.assumedOutputTokens = Math.max(0, assumedOutputTokens);
        if (providers.isEmpty()) {
            throw new IllegalArgumentException("at least one provider is required");
        }
        this.providers = providers.stream().sorted(Comparator.comparing(Provider::name)).toList();
        this.defaultStrategy = Strategy.parse(strategy, Strategy.ROUND_ROBIN);
    }

    /** The preferred provider by strategy alone, ignoring capabilities and policies. */
    public Provider choose(String routeBy) {
        return pick(providers, strategyFor(routeBy), 0);
    }

    private Strategy strategyFor(String routeBy) {
        return switch (routeBy == null ? "" : routeBy.trim().toLowerCase(Locale.ROOT)) {
            case "cost" -> Strategy.LOWEST_COST;
            case "latency" -> Strategy.LOWEST_LATENCY;
            default -> defaultStrategy;
        };
    }

    private Provider pick(List<Provider> pool, Strategy strategy, long inputTokens) {
        return switch (strategy) {
            case ROUND_ROBIN -> pool.get(Math.floorMod(counter.getAndIncrement(), pool.size()));
            case LOWEST_COST -> pool.stream()
                    .min(Comparator.<Provider>comparingDouble(p -> estimateCostUsd(p, inputTokens))
                            .thenComparingDouble(Provider::costPerRequest))
                    .orElseThrow();
            case LOWEST_LATENCY -> pool.stream()
                    .min(Comparator.comparingDouble(p -> latencyEwma(p.name())))
                    .orElseThrow();
        };
    }

    /** Preferred provider first, then the rest by observed latency (fastest first). */
    public List<Provider> candidates(String routeBy) {
        return candidates(RouteOptions.of(routeBy), 0);
    }

    /**
     * The providers that may serve this request, in the order to try them.
     *
     * @param inputTokens estimated size of the prompt, used for context limits and cost
     * @throws NoCapableProviderException if no provider qualifies
     */
    public List<Provider> candidates(RouteOptions options, long inputTokens) {
        List<Provider> eligible = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (Provider p : providers) {
            String reason = excludedBecause(p, options, inputTokens);
            if (reason == null) {
                eligible.add(p);
            } else {
                excluded.add(p.name() + " " + reason);
            }
        }
        if (eligible.isEmpty()) {
            throw new NoCapableProviderException("no provider can serve this request: " + String.join("; ", excluded));
        }
        int best = eligible.stream().mapToInt(p -> p.profile().priority()).min().orElse(0);
        List<Provider> top = eligible.stream().filter(p -> p.profile().priority() == best).toList();
        Provider first = pick(top, strategyFor(options.routeBy()), inputTokens);

        List<Provider> ordered = new ArrayList<>();
        ordered.add(first);
        eligible.stream()
                .filter(p -> !p.name().equals(first.name()))
                .sorted(Comparator.<Provider>comparingInt(p -> p.profile().priority())
                        .thenComparingDouble(p -> latencyEwma(p.name())))
                .forEach(ordered::add);
        return ordered;
    }

    /** Why this provider cannot serve the request, or null if it can. */
    private String excludedBecause(Provider p, RouteOptions options, long inputTokens) {
        ProviderProfile profile = p.profile();
        if (disabled.containsKey(p.name())) {
            return "is switched off";
        }
        if (!profile.allows(options.tenant())) {
            return "is not open to this tenant";
        }
        Set<String> missing = profile.missing(options.requires());
        if (!missing.isEmpty()) {
            return "lacks " + String.join(", ", missing);
        }
        if (profile.maxInputTokens() > 0 && inputTokens > profile.maxInputTokens()) {
            return "takes at most " + profile.maxInputTokens() + " tokens but the prompt is about " + inputTokens;
        }
        if (options.maxCostUsd() != null) {
            double estimate = estimateCostUsd(p, inputTokens);
            if (estimate > options.maxCostUsd()) {
                return String.format(Locale.ROOT, "would cost about $%.6f, over the budget of $%.6f",
                        estimate, options.maxCostUsd());
            }
        }
        return null;
    }

    /** Dollars one call is expected to cost: the prompt, plus an assumed answer length. */
    public double estimateCostUsd(Provider p, long inputTokens) {
        return p.profile().costUsd(inputTokens, assumedOutputTokens);
    }

    public int assumedOutputTokens() {
        return assumedOutputTokens;
    }

    public Provider provider(String name) {
        return providers.stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
    }

    /** Switches a provider off (no new requests are routed to it) or back on. Returns false for an unknown name. */
    public boolean setEnabled(String name, boolean enabled) {
        if (provider(name) == null) {
            return false;
        }
        if (enabled) {
            disabled.remove(name);
        } else {
            disabled.put(name, Boolean.TRUE);
        }
        return true;
    }

    public boolean isEnabled(String name) {
        return !disabled.containsKey(name);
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
