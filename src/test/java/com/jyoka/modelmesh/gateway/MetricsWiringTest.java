package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Checks that requests and provider calls end up in the metrics. */
class MetricsWiringTest {

    private static class SwitchableProvider implements Provider {
        final AtomicBoolean down = new AtomicBoolean();
        private final String name;

        SwitchableProvider(String name, boolean down) {
            this.name = name;
            this.down.set(down);
        }

        public String name() {
            return name;
        }

        public String chat(ChatRequest request) {
            if (down.get()) {
                throw new ProviderException(name + " is down");
            }
            return "ok from " + name;
        }
    }

    private static ChatRequest request(String prompt) {
        return new ChatRequest(prompt, "client-1");
    }

    private final Metrics metrics = new Metrics();

    private ChatService service(ResilientCaller caller, SwitchableProvider a, SwitchableProvider b,
                                int breakerThreshold, RateLimiter limiter) {
        Gateway gateway = new Gateway(new Router(List.of(a, b), "round-robin"), caller,
                new CircuitBreakers(breakerThreshold, 60_000), metrics);
        return new ChatService(limiter, new ResponseCache(100, 60_000), gateway, metrics);
    }

    @Test
    void countsCacheMissesAndHitsAndRecordsLatency() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, new SwitchableProvider("mock-a", false),
                    new SwitchableProvider("mock-b", false), 5, new RateLimiter(1000, 1000));

            service.handle(request("hello"), null, false);
            service.handle(request("hello"), null, false);

            assertThat(metrics.requestsByOutcome()).isEqualTo(Map.of("success", 2L));
            assertThat(metrics.requestsByCache()).isEqualTo(Map.of("miss", 1L, "hit", 1L));
            assertThat(metrics.requestLatency().count()).isEqualTo(2);
        }
    }

    @Test
    void countsFailedRequestsByOutcome() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, new SwitchableProvider("mock-a", true),
                    new SwitchableProvider("mock-b", true), 100, new RateLimiter(1, 0.001));

            assertThatThrownBy(() -> service.handle(request("one"), null, false))
                    .isInstanceOf(ProviderException.class);
            assertThatThrownBy(() -> service.handle(request("two"), null, false))
                    .isInstanceOf(RateLimitExceededException.class);

            assertThat(metrics.requestsByOutcome())
                    .isEqualTo(Map.of("provider_error", 1L, "rate_limited", 1L));
            assertThat(metrics.requestLatency().count()).isZero();
        }
    }

    @Test
    void recordsFailoversAndPerProviderResults() {
        try (ResilientCaller caller = new ResilientCaller(1000, 2, 1, 10)) {
            ChatService service = service(caller, new SwitchableProvider("mock-a", true),
                    new SwitchableProvider("mock-b", false), 100, new RateLimiter(1000, 1000));

            service.handle(request("hello"), null, false); // round-robin tries mock-a first

            assertThat(metrics.failovers()).isEqualTo(1);
            assertThat(metrics.requestsByProvider()).isEqualTo(Map.of("mock-b", 1L));
            Map<String, Map<String, Long>> calls = metrics.providerCallCounts();
            assertThat(calls.get("mock-a")).isEqualTo(Map.of("failure", 1L));
            assertThat(calls.get("mock-b")).isEqualTo(Map.of("success", 1L));
        }
    }

    @Test
    void countsCircuitOpenSkipsOnceAProviderIsTripped() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new SwitchableProvider("mock-a", true),
                    new SwitchableProvider("mock-b", false), 3, new RateLimiter(1000, 1000));

            for (int i = 1; i <= 20; i++) {
                service.handle(request("prompt " + i), null, false);
            }

            // request 1 burns mock-a's 3 attempts and opens its circuit;
            // requests 3, 5, ..., 19 would start at mock-a and are passed over
            Map<String, Map<String, Long>> calls = metrics.providerCallCounts();
            assertThat(calls.get("mock-a")).isEqualTo(Map.of("failure", 1L, "circuit_open", 9L));
            assertThat(calls.get("mock-b")).isEqualTo(Map.of("success", 20L));
            assertThat(metrics.providerLatency("mock-a").count()).isZero();
            assertThat(metrics.providerLatency("mock-b").count()).isEqualTo(20);
            assertThat(metrics.requestsByOutcome()).isEqualTo(Map.of("success", 20L));
        }
    }
}
