package com.jyoka.modelmesh.experiment;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.Completion;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.routing.Router;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two ways to try a provider on real traffic.
 *
 * <b>Canary:</b> a share of requests goes to the canary provider first. Everything else about the request is normal, so if the
 * canary fails the request fails over to the next provider and the caller never notices. Which requests are canaried is decided
 * by a hash of the tenant and the prompt, so the same request always gets the same answer to "is this one a canary?", on every
 * instance, and a cached answer never mixes versions.
 *
 * <b>Shadow:</b> after a request has been answered, a share of requests is sent a second time to the shadow provider in the
 * background. The caller never waits for it and never sees its answer or its failures; only the metrics do (result, latency,
 * cost and output size next to the real answer's). Shadow calls are not charged to a tenant's budget, are not counted as the
 * tenant's usage, and do not touch circuit breakers, retries or the latency figures routing uses. They run on a small bounded
 * pool and are dropped (and counted) when it is full, so a slow shadow provider cannot slow or exhaust the gateway.
 */
public class Experiments implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Experiments.class);

    /** provider is null when the experiment is off. */
    public record Setting(String provider, double percent) {
        static final Setting OFF = new Setting(null, 0);

        public boolean active() {
            return provider != null && percent > 0;
        }
    }

    private final Router router;
    private final Metrics metrics;
    private final ThreadPoolExecutor pool;
    private volatile Setting canary = Setting.OFF;
    private volatile Setting shadow = Setting.OFF;

    public Experiments(Router router, Metrics metrics) {
        this(router, metrics, 4, 64);
    }

    public Experiments(Router router, Metrics metrics, int shadowThreads, int shadowQueue) {
        this.router = router;
        this.metrics = metrics;
        this.pool = new ThreadPoolExecutor(Math.max(1, shadowThreads), Math.max(1, shadowThreads), 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(1, shadowQueue)), r -> {
                    Thread t = new Thread(r, "shadow-call");
                    t.setDaemon(true);
                    return t;
                });
    }

    /** No experiments and no router: for tests and for code built without Spring. */
    public static Experiments disabled() {
        return new Experiments(null, new Metrics(), 1, 1);
    }

    public Setting canary() {
        return canary;
    }

    public Setting shadow() {
        return shadow;
    }

    /** provider null or blank, or percent 0, turns the canary off. An unknown provider or a percent outside 0..100 is refused. */
    public void setCanary(String provider, double percent) {
        canary = validated(provider, percent);
    }

    public void setShadow(String provider, double percent) {
        shadow = validated(provider, percent);
    }

    private Setting validated(String provider, double percent) {
        if (Double.isNaN(percent) || percent < 0 || percent > 100) {
            throw new IllegalArgumentException("percent must be between 0 and 100");
        }
        if (provider == null || provider.isBlank() || percent == 0) {
            return Setting.OFF;
        }
        if (router == null || router.provider(provider.trim()) == null) {
            throw new IllegalArgumentException("no provider named " + provider);
        }
        return new Setting(provider.trim(), percent);
    }

    /** A number in [0, 100) that depends only on the salt, the tenant and the prompt. */
    static double bucket(String salt, String tenant, String prompt) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] h = sha.digest((salt + "\u0000" + (tenant == null ? "" : tenant) + "\u0000" + prompt)
                    .getBytes(StandardCharsets.UTF_8));
            long v = ((h[0] & 0xFFL) << 24) | ((h[1] & 0xFFL) << 16) | ((h[2] & 0xFFL) << 8) | (h[3] & 0xFFL);
            return (v % 1_000_000L) / 10_000.0;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Puts the canary first when this request is one of the canaried share. The canary must already be a candidate (so it
     * is enabled and allowed for this request: capabilities, tenant rules, price limits all still apply). The other
     * candidates keep their order and are the failover.
     */
    public List<Provider> applyCanary(List<Provider> candidates, String tenant, String prompt) {
        Setting c = canary;
        if (!c.active() || candidates.size() < 2 || candidates.get(0).name().equals(c.provider())) {
            return candidates;
        }
        Provider chosen = null;
        for (Provider p : candidates) {
            if (p.name().equals(c.provider())) {
                chosen = p;
                break;
            }
        }
        if (chosen == null || bucket("canary", tenant, prompt) >= c.percent()) {
            return candidates;
        }
        List<Provider> reordered = new ArrayList<>(candidates.size());
        reordered.add(chosen);
        for (Provider p : candidates) {
            if (p != chosen) {
                reordered.add(p);
            }
        }
        metrics.canaryAssigned(chosen.name());
        com.jyoka.modelmesh.tracing.Tracer.current().attr("mesh.canary", chosen.name());
        return reordered;
    }

    /**
     * Sends the same request to the shadow provider in the background when this request is in the shadowed share.
     * Never throws and never blocks the caller.
     *
     * @param answeredBy   the provider that gave the real answer
     * @param primaryText  its text, to compare with the shadow's
     * @param primaryUsage its tokens
     * @param primaryMs    how long the real answer took
     * @param primaryCost  what the real answer cost in US dollars
     */
    public void maybeShadow(ChatRequest request, String tenant, Set<String> requires, String answeredBy,
                            String primaryText, Usage primaryUsage, long primaryMs, double primaryCost) {
        try {
            Setting s = shadow;
            if (!s.active() || router == null || s.provider().equals(answeredBy)) {
                return;
            }
            Provider provider = router.provider(s.provider());
            if (provider == null || !router.isEnabled(s.provider())) {
                return;
            }
            var profile = provider.profile();
            if ((!profile.tenants().isEmpty() && (tenant == null || !profile.tenants().contains(tenant)))
                    || (requires != null && !requires.isEmpty() && !profile.hasAll(requires))) {
                return; // the shadow provider may not serve this request for real, so it does not see it as a shadow either
            }
            if (bucket("shadow", tenant, request.prompt()) >= s.percent()) {
                return;
            }
            try {
                pool.execute(() -> runShadow(provider, request, primaryText, primaryUsage, primaryMs, primaryCost));
            } catch (RejectedExecutionException full) {
                metrics.shadowResult(provider.name(), "dropped", 0, 0, 0, 0, 0, 0);
            }
        } catch (RuntimeException e) {
            log.warn("Could not start a shadow call: {}", e.toString());
        }
    }

    private void runShadow(Provider provider, ChatRequest request, String primaryText, Usage primaryUsage,
                           long primaryMs, double primaryCost) {
        long start = System.nanoTime();
        try {
            Completion c = provider.complete(request);
            long ms = (System.nanoTime() - start) / 1_000_000;
            Usage u = c.usage() == null ? Usage.NONE : c.usage();
            String result = c.text() != null && c.text().equals(primaryText) ? "same" : "different";
            metrics.shadowResult(provider.name(), result, ms, primaryMs, provider.profile().costUsd(u), primaryCost,
                    u.outputTokens(), primaryUsage == null ? 0 : primaryUsage.outputTokens());
        } catch (RuntimeException e) {
            metrics.shadowResult(provider.name(), "error", (System.nanoTime() - start) / 1_000_000, 0, 0, 0, 0, 0);
        }
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
