package com.jyoka.modelmesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.gateway.StreamSink;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderBusyException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.AdaptiveLimiter;
import com.jyoka.modelmesh.resilience.AdaptiveLimits;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the spans look like for real gateway work: the routing span, one span per provider call, and failures. */
class GatewayTracingTest {

    private final RecordingExporter exporter = new RecordingExporter();
    private final Tracer tracer = Tracer.recording(exporter, 1.0);

    private Gateway gateway(ResilientCaller caller, AdaptiveLimits limits, long hedgeMs, MockProvider... providers) {
        Router router = new Router(List.of(providers), "round-robin");
        return new Gateway(router, caller, new CircuitBreakers(1000, 60_000), new Metrics(), hedgeMs, 0, 0, limits,
                tracer);
    }

    private static ChatRequest ask(String p) {
        return new ChatRequest(p, "c");
    }

    @Test
    void aSuccessfulRequestIsOneRouteSpanWithOneProviderCallInside() throws Exception {
        MockProvider a = new MockProvider("mock-a", 5, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, AdaptiveLimits.disabled(), 0, a)) {
            Span request = tracer.startServer("POST /v1/chat", null);
            try (Tracer.Scope ignored = tracer.open(request)) {
                gateway.route(ask("hello tracing"), RouteOptions.of(null));
            }
            request.end();

            Span route = exporter.only("gateway.route");
            Span call = exporter.only("provider.call");
            assertThat(route.parentSpanId()).isEqualTo(request.spanId());
            assertThat(call.parentSpanId()).isEqualTo(route.spanId());
            assertThat(call.traceId()).isEqualTo(request.traceId());
            assertThat(call.name()).isEqualTo("provider.call mock-a");
            assertThat(call.kind()).isEqualTo(Span.Kind.CLIENT);
            assertThat(call.attributes().get("mesh.provider")).isEqualTo("mock-a");
            assertThat(call.attributes().get("mesh.outcome")).isEqualTo("success");
            assertThat(call.attributes().get("mesh.attempts")).isEqualTo(1L);
            assertThat((Long) call.attributes().get("mesh.tokens.output")).isGreaterThan(0L);
            assertThat(call.errorMessage()).isNull();
            assertThat(route.attributes().get("mesh.provider")).isEqualTo("mock-a");
            assertThat(route.attributes().get("mesh.candidates")).isEqualTo("mock-a");
            assertThat(route.attributes().get("mesh.failovers")).isEqualTo(0L);
            assertThat(call.endEpochNanos() - call.startEpochNanos()).isGreaterThanOrEqualTo(4_000_000L);
        }
    }

    @Test
    void aFailoverShowsBothProviderCallsTheFailedOneInError() throws Exception {
        MockProvider broken = new MockProvider("a-broken", 0, 1.0, 1.0);
        MockProvider good = new MockProvider("b-good", 0, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, AdaptiveLimits.disabled(), 0, broken, good)) {
            Span request = tracer.startServer("POST /v1/chat", null);
            try (Tracer.Scope ignored = tracer.open(request)) {
                gateway.route(ask("failover please"), RouteOptions.of(null));
            }

            List<Span> calls = exporter.all("provider.call");
            assertThat(calls).hasSize(2);
            Span failed = calls.stream().filter(s -> s.name().endsWith("a-broken")).findFirst().orElseThrow();
            Span worked = calls.stream().filter(s -> s.name().endsWith("b-good")).findFirst().orElseThrow();
            assertThat(failed.attributes().get("mesh.outcome")).isEqualTo("failure");
            assertThat(failed.errorMessage()).isNotNull();
            assertThat(worked.attributes().get("mesh.outcome")).isEqualTo("success");
            assertThat(failed.parentSpanId()).isEqualTo(worked.parentSpanId());
            assertThat(exporter.only("gateway.route").attributes().get("mesh.failovers")).isEqualTo(1L);
            assertThat(exporter.only("gateway.route").errorMessage()).isNull();
        }
    }

    @Test
    void whenEveryProviderFailsTheRouteSpanIsInError() throws Exception {
        MockProvider broken = new MockProvider("only", 0, 1.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, AdaptiveLimits.disabled(), 0, broken)) {
            Span request = tracer.startServer("POST /v1/chat", null);
            try (Tracer.Scope ignored = tracer.open(request)) {
                assertThatThrownBy(() -> gateway.route(ask("nope"), RouteOptions.of(null)))
                        .isInstanceOf(RuntimeException.class);
            }

            assertThat(exporter.only("gateway.route").errorMessage()).contains("all providers failed");
        }
    }

    @Test
    void aHedgedRequestKeepsBothCallsUnderTheSameRouteSpanEvenOnOtherThreads() throws Exception {
        MockProvider slow = new MockProvider("a-slow", 300, 0.0, 1.0);
        MockProvider fast = new MockProvider("b-fast", 10, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, AdaptiveLimits.disabled(), 50, slow, fast)) {
            Span request = tracer.startServer("POST /v1/chat", null);
            try (Tracer.Scope ignored = tracer.open(request)) {
                gateway.route(ask("hedge me"), RouteOptions.of(null));
            }
            Thread.sleep(400); // let the slow, losing call finish so its span is exported

            Span route = exporter.only("gateway.route");
            List<Span> calls = exporter.all("provider.call");
            assertThat(calls).hasSize(2);
            for (Span c : calls) {
                assertThat(c.parentSpanId()).isEqualTo(route.spanId());
                assertThat(c.traceId()).isEqualTo(request.traceId());
            }
            assertThat(route.attributes().get("mesh.hedged")).isEqualTo(true);
            assertThat(route.attributes().get("mesh.provider")).isEqualTo("b-fast");
        }
    }

    @Test
    void aShedCallIsSpannedWithItsOutcomeAndIsNotAnError() throws Exception {
        MockProvider p = new MockProvider("only", 300, 0.0, 1.0);
        AdaptiveLimits limits = new AdaptiveLimits(true, new AdaptiveLimiter.Config(1, 1, 1, 1.5, 0.9, 10_000));
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, limits, 0, p)) {
            Thread first = new Thread(() -> gateway.route(ask("one"), RouteOptions.of(null)));
            first.start();
            Thread.sleep(80);
            Span request = tracer.startServer("POST /v1/chat", null);
            try (Tracer.Scope ignored = tracer.open(request)) {
                assertThatThrownBy(() -> gateway.route(ask("two"), RouteOptions.of(null)))
                        .isInstanceOf(ProviderBusyException.class);
            }
            first.join();

            Span shed = exporter.all("provider.call").stream()
                    .filter(s -> "shed".equals(s.attributes().get("mesh.outcome"))).findFirst().orElseThrow();
            assertThat(shed.errorMessage()).isNull();
        }
    }

    @Test
    void aStreamIsSpannedToo() throws Exception {
        MockProvider p = new MockProvider("only", 0, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, AdaptiveLimits.disabled(), 0, p)) {
            Span request = tracer.startServer("POST /v1/chat/stream", null);
            try (Tracer.Scope ignored = tracer.open(request)) {
                gateway.routeStream(ask("stream me"), RouteOptions.of(null), new StreamSink() {
                    @Override
                    public void start(String provider, String model) {
                    }

                    @Override
                    public void delta(String text) {
                    }
                });
            }

            Span route = exporter.only("gateway.route_stream");
            Span stream = exporter.only("provider.stream");
            assertThat(stream.parentSpanId()).isEqualTo(route.spanId());
            assertThat(stream.attributes().get("mesh.outcome")).isEqualTo("success");
        }
    }

    @Test
    void theRequestSpanGetsTheCacheResultTenantAndProvider() throws Exception {
        MockProvider p = new MockProvider("only", 0, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, AdaptiveLimits.disabled(), 0, p)) {
            ChatService service = new ChatService(new RateLimiter(1000, 1000), new ResponseCache(100, 60_000), gateway,
                    new Metrics());
            Span miss = tracer.startServer("POST /v1/chat", null);
            try (Tracer.Scope ignored = tracer.open(miss)) {
                service.ask(ask("same question"), RouteOptions.of(null).withTenant("acme"), false);
            }
            Span hit = tracer.startServer("POST /v1/chat", null);
            try (Tracer.Scope ignored = tracer.open(hit)) {
                service.ask(ask("same question"), RouteOptions.of(null).withTenant("acme"), false);
            }

            assertThat(miss.attributes().get("mesh.cache")).isEqualTo("miss");
            assertThat(hit.attributes().get("mesh.cache")).isEqualTo("hit");
            assertThat(hit.attributes().get("mesh.tenant")).isEqualTo("acme");
            assertThat(miss.attributes().get("mesh.provider")).isEqualTo("only");
        }
    }

    @Test
    void withTracingOffTheGatewayWorksAndRecordsNothing() throws Exception {
        MockProvider p = new MockProvider("only", 0, 0.0, 1.0);
        Router router = new Router(List.of(p), "round-robin");
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 1000))) {
            assertThat(gateway.route(ask("quiet"), RouteOptions.of(null)).provider()).isEqualTo("only");
        }
        assertThat(exporter.spans()).isEmpty();
    }
}
