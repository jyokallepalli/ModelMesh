package com.jyoka.modelmesh.budget;

import com.jyoka.modelmesh.metrics.Metrics;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Spend limits per tenant. A tenant has a limit in US dollars for each window (a UTC day by default). Before a
 * request calls a provider the gateway asks {@link #check}; after the answer it reports the cost with
 * {@link #charge}. Answers from the cache and shared answers cost nothing and are never refused.
 *
 * This is a soft cap: requests that are already running when the limit is reached still finish and are charged, so a
 * tenant can go over by what was in flight (at most its concurrent requests times the cost of one request).
 *
 * If the store (Redis) fails the request goes ahead and the failure is counted, the same choice as for the rate limit:
 * an outage of the counter must not become an outage of the gateway.
 */
public class BudgetService {
    private static final Logger log = LoggerFactory.getLogger(BudgetService.class);

    /** What a tenant sees at GET /v1/usage. */
    public record Usage(boolean enabled, String tenant, long windowStartEpochSec, long windowEndEpochSec,
                        double spentUsd, double limitUsd) {
        /** limitUsd is 0 when the tenant has no limit. */
        public double remainingUsd() {
            return limitUsd > 0 ? Math.max(0, limitUsd - spentUsd) : 0;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenant", tenant);
            m.put("budgetEnabled", enabled);
            m.put("windowStart", java.time.Instant.ofEpochSecond(windowStartEpochSec).toString());
            m.put("windowEnd", java.time.Instant.ofEpochSecond(windowEndEpochSec).toString());
            m.put("spentUsd", spentUsd);
            if (limitUsd > 0) {
                m.put("limitUsd", limitUsd);
                m.put("remainingUsd", remainingUsd());
            }
            return m;
        }
    }

    private static final double MICROS = 1_000_000.0;

    private final boolean enabled;
    private final BudgetStore store;
    private final long windowSeconds;
    private final double defaultLimitUsd;
    private final Map<String, Double> limits;
    private final Metrics metrics;
    private final LongSupplier clockMs;
    private long lastWarnMs;

    public BudgetService(BudgetStore store, long windowSeconds, double defaultLimitUsd, Map<String, Double> tenantLimits,
                         Metrics metrics, LongSupplier clockMs) {
        this(true, store, windowSeconds, defaultLimitUsd, tenantLimits, metrics, clockMs);
    }

    private BudgetService(boolean enabled, BudgetStore store, long windowSeconds, double defaultLimitUsd,
                          Map<String, Double> tenantLimits, Metrics metrics, LongSupplier clockMs) {
        this.enabled = enabled;
        this.store = store;
        this.windowSeconds = Math.max(1, windowSeconds);
        this.defaultLimitUsd = defaultLimitUsd;
        this.limits = Map.copyOf(tenantLimits);
        this.metrics = metrics;
        this.clockMs = clockMs;
    }

    public static BudgetService disabled() {
        return new BudgetService(false, new InMemoryBudgetStore(), 86_400, 0, Map.of(), new Metrics(),
                System::currentTimeMillis);
    }

    /** Reads "acme:5.0,ops:20" into a map; a mistake stops the start-up with a message that names it. */
    public static Map<String, Double> parseLimits(String text) {
        Map<String, Double> result = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return result;
        }
        for (String entry : text.split(",")) {
            String e = entry.trim();
            if (e.isEmpty()) {
                continue;
            }
            int colon = e.lastIndexOf(':');
            if (colon <= 0 || colon == e.length() - 1) {
                throw new IllegalArgumentException("mesh.budget.tenants: \"" + e + "\" should look like tenant:usd");
            }
            String tenant = e.substring(0, colon).trim();
            try {
                double usd = Double.parseDouble(e.substring(colon + 1).trim());
                if (usd < 0 || Double.isNaN(usd) || Double.isInfinite(usd)) {
                    throw new NumberFormatException();
                }
                result.put(tenant, usd);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("mesh.budget.tenants: \"" + e + "\" has no valid dollar amount");
            }
        }
        return result;
    }

    public boolean enabled() {
        return enabled;
    }

    /** The limit for a tenant in US dollars, or 0 when it has none (0 in a setting means no limit). */
    public double limitUsd(String tenant) {
        Double own = tenant == null ? null : limits.get(tenant);
        return own != null ? own : defaultLimitUsd;
    }

    private long window() {
        return Math.floorDiv(clockMs.getAsLong() / 1000, windowSeconds);
    }

    /** Throws BudgetExceededException when the tenant has reached its limit for this window. */
    public void check(String tenant) {
        if (!enabled || tenant == null) {
            return;
        }
        double limit = limitUsd(tenant);
        if (limit <= 0) {
            return;
        }
        long window = window();
        long spentMicros;
        try {
            spentMicros = store.spentMicros(tenant, window);
        } catch (RuntimeException e) {
            storeFailed("read", e);
            return;
        }
        if (spentMicros >= Math.round(limit * MICROS)) {
            metrics.budgetRejected();
            long endSec = (window + 1) * windowSeconds;
            long retryAfter = Math.max(1, endSec - clockMs.getAsLong() / 1000);
            throw new BudgetExceededException(tenant, limit, spentMicros / MICROS, retryAfter);
        }
    }

    /** Adds what a request cost. Free requests and tenants without a limit are not counted. */
    public void charge(String tenant, double costUsd) {
        if (!enabled || tenant == null || costUsd <= 0 || limitUsd(tenant) <= 0) {
            return;
        }
        try {
            store.addMicros(tenant, window(), Math.max(1, Math.round(costUsd * MICROS)), windowSeconds * 2_000);
        } catch (RuntimeException e) {
            storeFailed("write", e);
        }
    }

    public Usage usage(String tenant) {
        long window = window();
        long spent = 0;
        if (enabled && tenant != null) {
            try {
                spent = store.spentMicros(tenant, window);
            } catch (RuntimeException e) {
                storeFailed("read", e);
            }
        }
        return new Usage(enabled && limitUsd(tenant) > 0, tenant, window * windowSeconds, (window + 1) * windowSeconds,
                spent / MICROS, enabled ? limitUsd(tenant) : 0);
    }

    private void storeFailed(String what, RuntimeException e) {
        metrics.budgetStoreError();
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (now - lastWarnMs > 30_000) {
                lastWarnMs = now;
                log.warn("Budget store {} failed, letting requests through without a budget check: {}", what,
                        e.toString());
            }
        }
    }
}
