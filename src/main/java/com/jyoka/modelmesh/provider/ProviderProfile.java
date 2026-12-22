package com.jyoka.modelmesh.provider;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * What the router needs to know about a provider besides its name: what it can do, how much text
 * it can take, what it costs, and the rules the operator set for it.
 *
 * @param capabilities    tags such as "chat", "reasoning", "long-context", "fast" (lower case)
 * @param maxInputTokens  longest prompt it accepts, in tokens; 0 means no limit
 * @param inputUsdPerMtok price in US dollars per million input tokens (0 if unknown or free)
 * @param outputUsdPerMtok price per million output tokens
 * @param priority        lower is tried first: a provider is only chosen by the routing strategy
 *                        when no available provider has a lower number
 * @param tenants         tenants allowed to use it; empty means every tenant
 * @param maxConcurrent   most calls in flight at once; 0 means no limit. Over the limit the gateway
 *                        skips to the next provider instead of queueing
 */
public record ProviderProfile(Set<String> capabilities, int maxInputTokens, double inputUsdPerMtok,
                              double outputUsdPerMtok, int priority, Set<String> tenants, int maxConcurrent) {

    public static final ProviderProfile DEFAULT =
            new ProviderProfile(Set.of("chat"), 0, 0, 0, 0, Set.of(), 0);

    public ProviderProfile {
        capabilities = Collections.unmodifiableSet(normalize(capabilities));
        tenants = Collections.unmodifiableSet(new LinkedHashSet<>(tenants));
        maxInputTokens = Math.max(0, maxInputTokens);
        maxConcurrent = Math.max(0, maxConcurrent);
        inputUsdPerMtok = Math.max(0, inputUsdPerMtok);
        outputUsdPerMtok = Math.max(0, outputUsdPerMtok);
    }

    /** True if the provider has every one of the required capabilities. */
    public boolean hasAll(Set<String> required) {
        return capabilities.containsAll(normalize(required));
    }

    public Set<String> missing(Set<String> required) {
        Set<String> missing = new LinkedHashSet<>(normalize(required));
        missing.removeAll(capabilities);
        return missing;
    }

    public boolean allows(String tenant) {
        return tenants.isEmpty() || (tenant != null && tenants.contains(tenant));
    }

    /** Dollars for a call of this many tokens, at this provider's prices. */
    public double costUsd(long inputTokens, long outputTokens) {
        return (inputTokens * inputUsdPerMtok + outputTokens * outputUsdPerMtok) / 1_000_000.0;
    }

    public double costUsd(Usage usage) {
        return usage == null ? 0.0 : costUsd(usage.inputTokens(), usage.outputTokens());
    }

    /** "a, b ,,C" becomes {a, b, c}. */
    public static Set<String> parseSet(String csv) {
        Set<String> out = new LinkedHashSet<>();
        if (csv != null) {
            out.addAll(Arrays.asList(csv.split(",")));
        }
        return normalize(out);
    }

    private static Set<String> normalize(Set<String> values) {
        Set<String> out = new LinkedHashSet<>();
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                out.add(v.trim().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }
}
