package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.experiment.Experiments;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.resilience.AdaptiveLimits;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.tracing.Tracer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The experiments inside the real routing: who answers, what a failing canary costs the caller, what a shadow never does. */
class GatewayExperimentsTest {

    private final Metrics metrics = new Metrics();
    private final MockProvider stable = new MockProvider("a-stable", 0, 0.0, 1.0);
    private final MockProvider fresh = new MockProvider("b-new", 0, 0.0, 1.0);
    private final Router router = new Router(List.of(stable, fresh), "round-robin");
    private final Experiments experiments = new Experiments(router, metrics);
    private final ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
    private final Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics, 0, 0, 0,
            AdaptiveLimits.disabled(), Tracer.noop(), experiments);

    @AfterEach
    void close() {
        experiments.close();
        caller.close();
    }

    private String prometheus() {
        StringBuilder sb = new StringBuilder();
        metrics.writePrometheus(sb);
        return sb.toString();
    }

    private Map<String, Integer> answers(int n) {
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < n; i++) {
            GatewayResult r = gateway.route(new ChatRequest("question " + i, "c"), RouteOptions.of("cost"));
            counts.merge(r.provider(), 1, Integer::sum);
        }
        return counts;
    }

    @Test
    void withoutExperimentsTheStrategyDecides() {
        // cost routing prefers the cheaper provider: b-new costs less here
        fresh.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 0.5, 1.0, 0,
                java.util.Set.of(), 0));
        stable.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 5.0, 10.0, 0,
                java.util.Set.of(), 0));

        assertThat(answers(50)).isEqualTo(Map.of("b-new", 50));
    }

    @Test
    void aCanaryTakesItsShareOfTheTrafficAndTheRestFollowsTheStrategy() {
        stable.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 0.5, 1.0, 0,
                java.util.Set.of(), 0));
        fresh.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 5.0, 10.0, 0,
                java.util.Set.of(), 0));
        experiments.setCanary("b-new", 20);

        Map<String, Integer> counts = answers(1000);

        assertThat(counts.get("b-new")).isBetween(160, 240);
        assertThat(counts.get("a-stable") + counts.get("b-new")).isEqualTo(1000);
    }

    @Test
    void aFailingCanaryCostsTheCallerNothingBecauseTheRequestFailsOver() {
        fresh.setFailureRate(1.0);
        experiments.setCanary("b-new", 100);

        for (int i = 0; i < 20; i++) {
            GatewayResult r = gateway.route(new ChatRequest("question " + i, "c"), RouteOptions.of(null));
            assertThat(r.provider()).isEqualTo("a-stable");
        }
        assertThat(prometheus()).contains("mesh_canary_requests_total{provider=\"b-new\"}");
    }

    @Test
    void aShadowDoesNotChangeTheAnswerEvenWhenItFails() throws Exception {
        fresh.setFailureRate(1.0);
        experiments.setShadow("b-new", 100);
        stable.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 0.5, 1.0, 0,
                java.util.Set.of(), 0));
        fresh.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 5.0, 10.0, 0,
                java.util.Set.of(), 0));

        GatewayResult r = gateway.route(new ChatRequest("shadowed question", "c"), RouteOptions.of("cost"));

        assertThat(r.provider()).isEqualTo("a-stable");
        assertThat(r.text()).isEqualTo("[a-stable] echo: shadowed question");
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && !prometheus().contains("result=\"error\"")) {
            Thread.sleep(10);
        }
        assertThat(prometheus()).contains("mesh_shadow_requests_total{provider=\"b-new\",result=\"error\"} 1");
    }

    @Test
    void shadowCallsAreNotCountedAsProviderTrafficOrTouchTheCircuitBreaker() throws Exception {
        fresh.setFailureRate(1.0);
        experiments.setShadow("b-new", 100);
        stable.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 0.5, 1.0, 0,
                java.util.Set.of(), 0));
        fresh.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(java.util.Set.of("chat"), 0, 5.0, 10.0, 0,
                java.util.Set.of(), 0));

        for (int i = 0; i < 30; i++) { // 30 failing shadow calls would open a breaker with threshold 5
            gateway.route(new ChatRequest("q" + i, "c"), RouteOptions.of("cost"));
        }
        Thread.sleep(300);

        assertThat(prometheus()).doesNotContain("provider=\"b-new\",outcome=\"failure\"");
        GatewayResult still = gateway.route(new ChatRequest("later", "c"), RouteOptions.of("cost"));
        assertThat(still.provider()).isEqualTo("a-stable");
        fresh.setFailureRate(0.0);
        experiments.setShadow("", 0);
        experiments.setCanary("b-new", 100);
        assertThat(gateway.route(new ChatRequest("canary now", "c"), RouteOptions.of("cost")).provider())
                .isEqualTo("b-new"); // its breaker is still closed: the shadow failures never reached it
    }
}
