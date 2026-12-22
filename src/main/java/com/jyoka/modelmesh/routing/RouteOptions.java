package com.jyoka.modelmesh.routing;

import com.jyoka.modelmesh.provider.ProviderProfile;
import java.util.Set;

/**
 * What one request asks of the router, besides its prompt.
 *
 * @param routeBy   "cost" or "latency" to override the default strategy, or null
 * @param requires  capabilities the provider must have, such as "reasoning" or "long-context"
 * @param maxCostUsd most the client will pay for this request (estimated before the call), or null
 * @param timeoutMs the longest the whole request may take, retries and failover included, or null
 * @param tenant    who is asking (null when authentication is off); some providers are limited to tenants
 */
public record RouteOptions(String routeBy, Set<String> requires, Double maxCostUsd, Long timeoutMs, String tenant) {

    public RouteOptions {
        requires = requires == null ? Set.of() : Set.copyOf(requires);
    }

    public static RouteOptions of(String routeBy) {
        return new RouteOptions(routeBy, Set.of(), null, null, null);
    }

    public RouteOptions withTenant(String tenant) {
        return new RouteOptions(routeBy, requires, maxCostUsd, timeoutMs, tenant);
    }

    /**
     * Builds the options from the raw header values (any of them may be null).
     * X-Require is a comma separated list; X-Max-Cost-Usd and X-Timeout-Ms are numbers above zero.
     */
    public static RouteOptions fromHeaders(String routeBy, String require, String maxCostUsd, String timeoutMs,
                                           String tenant) {
        Double budget = null;
        if (maxCostUsd != null && !maxCostUsd.isBlank()) {
            try {
                budget = Double.valueOf(maxCostUsd.trim());
            } catch (NumberFormatException e) {
                throw new InvalidRequestException("X-Max-Cost-Usd must be a number, for example 0.002");
            }
            if (!(budget > 0) || Double.isInfinite(budget)) {
                throw new InvalidRequestException("X-Max-Cost-Usd must be above zero");
            }
        }
        Long timeout = null;
        if (timeoutMs != null && !timeoutMs.isBlank()) {
            try {
                timeout = Long.valueOf(timeoutMs.trim());
            } catch (NumberFormatException e) {
                throw new InvalidRequestException("X-Timeout-Ms must be a whole number of milliseconds");
            }
            if (timeout <= 0) {
                throw new InvalidRequestException("X-Timeout-Ms must be above zero");
            }
        }
        return new RouteOptions(routeBy, ProviderProfile.parseSet(require), budget, timeout, tenant);
    }
}
