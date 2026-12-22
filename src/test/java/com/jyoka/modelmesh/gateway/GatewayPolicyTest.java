package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderBusyException;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.resilience.CircuitBreaker;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.NoCapableProviderException;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Capabilities, priorities and the concurrency cap, seen through the gateway. */
class GatewayPolicyTest {

    private final Metrics metrics = new Metrics();

    private static MockProvider mock(String name, long latencyMs, double failureRate, String caps, int priority,
                                     int maxConcurrent) {
        MockProvider p = new MockProvider(name, latencyMs, failureRate, 1.0);
        p.setChunkDelayMs(0);
        p.setProfile(new ProviderProfile(ProviderProfile.parseSet(caps), 0, 1.0, 2.0, priority, Set.of(), maxConcurrent));
        return p;
    }

    private Gateway gateway(ResilientCaller caller, CircuitBreakers breakers, MockProvider... providers) {
        return new Gateway(new Router(List.of(providers), "round-robin"), caller, breakers, metrics);
    }

    private static ChatRequest ask() {
        return new ChatRequest("alpha beta gamma", "c");
    }

    private static RouteOptions needs(String caps) {
        return RouteOptions.fromHeaders(null, caps, null, null, null);
    }

    @Test
    void aRequiredCapabilityDecidesWhoAnswers() {
        MockProvider thinker = mock("thinker", 0, 0.0, "chat,reasoning", 0, 0);
        MockProvider talker = mock("talker", 0, 0.0, "chat", 0, 0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), thinker, talker)) {

            for (int i = 0; i < 4; i++) {
                assertThat(gateway.route(ask(), needs("reasoning")).provider()).isEqualTo("thinker");
            }
        }
    }

    @Test
    void anImpossibleRequestFailsBeforeAnyProviderIsCalled() {
        MockProvider talker = mock("talker", 0, 0.0, "chat", 0, 0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), talker)) {

            assertThatThrownBy(() -> gateway.route(ask(), needs("reasoning")))
                    .isInstanceOf(NoCapableProviderException.class)
                    .hasMessageContaining("talker lacks reasoning");

            assertThat(metrics.providerCallCounts()).isEmpty();
        }
    }

    @Test
    void failoverStaysInsideTheCapableProviders() {
        MockProvider brokenThinker = mock("a-thinker", 0, 1.0, "chat,reasoning", 0, 0);
        MockProvider talker = mock("b-talker", 0, 0.0, "chat", 0, 0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), brokenThinker, talker)) {

            // The only provider that can reason is broken: the client gets an error, not a wrong answer.
            assertThatThrownBy(() -> gateway.route(ask(), needs("reasoning")))
                    .hasMessageContaining("a-thinker");
            assertThat(metrics.providerCallCounts().containsKey("b-talker")).isFalse();
        }
    }

    @Test
    void aProviderAtItsConcurrencyLimitIsSkippedAndTheNextOneAnswers() throws Exception {
        MockProvider limited = mock("a-limited", 400, 0.0, "chat", 0, 1);
        MockProvider spare = mock("b-spare", 0, 0.0, "chat", 1, 0);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), limited, spare)) {
            CompletableFuture<GatewayResult> first = CompletableFuture.supplyAsync(() -> gateway.route(ask(), RouteOptions.of(null)));
            Thread.sleep(120);
            assertThat(gateway.inFlight("a-limited")).isEqualTo(1);

            GatewayResult second = gateway.route(ask(), RouteOptions.of(null));

            assertThat(second.provider()).isEqualTo("b-spare");
            assertThat(second.failovers()).isEqualTo(1);
            assertThat(first.get().provider()).isEqualTo("a-limited");
            assertThat(gateway.inFlight("a-limited")).isZero();
            assertThat(metrics.providerCallCounts().get("a-limited")).containsEntry("busy", 1L);
        }
    }

    @Test
    void whenEveryProviderIsBusyTheErrorIsServiceUnavailableNotABadGateway() throws Exception {
        MockProvider only = mock("only", 400, 0.0, "chat", 0, 1);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), only)) {
            CompletableFuture<GatewayResult> first = CompletableFuture.supplyAsync(() -> gateway.route(ask(), RouteOptions.of(null)));
            Thread.sleep(120);

            assertThatThrownBy(() -> gateway.route(ask(), RouteOptions.of(null)))
                    .isInstanceOf(CircuitOpenException.class)
                    .hasMessageContaining("only is at its limit of 1 concurrent calls");
            first.get();
        }
    }

    @Test
    void beingBusyIsNotAFailureSoTheBreakerStaysClosed() throws Exception {
        MockProvider only = mock("only", 300, 0.0, "chat", 0, 1);
        CircuitBreakers breakers = new CircuitBreakers(1, 60_000);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, breakers, only)) {
            CompletableFuture<GatewayResult> first = CompletableFuture.supplyAsync(() -> gateway.route(ask(), RouteOptions.of(null)));
            Thread.sleep(100);
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> gateway.route(ask(), RouteOptions.of(null))).isInstanceOf(CircuitOpenException.class);
            }
            first.get();

            assertThat(breakers.stateOf("only")).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(ProviderBusyException.class.getSuperclass()).isEqualTo(CircuitOpenException.class);
        }
    }

    @Test
    void theSlotIsGivenBackAfterAFailureToo() {
        MockProvider broken = mock("broken", 0, 1.0, "chat", 0, 1);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(100, 60_000), broken)) {

            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> gateway.route(ask(), RouteOptions.of(null))).hasMessageContaining("broken");
                assertThat(gateway.inFlight("broken")).isZero();
            }
            assertThat(metrics.providerCallCounts().get("broken").getOrDefault("busy", 0L)).isZero();
        }
    }

    @Test
    void streamsRespectCapabilitiesAndTheConcurrencyCapToo() throws Exception {
        MockProvider thinker = mock("a-thinker", 0, 0.0, "chat,reasoning", 0, 1);
        thinker.setChunkDelayMs(150);
        MockProvider talker = mock("b-talker", 0, 0.0, "chat", 0, 0);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), thinker, talker)) {
            RecordingSink slowSink = new RecordingSink();
            CompletableFuture<GatewayResult> first =
                    CompletableFuture.supplyAsync(() -> gateway.routeStream(ask(), needs("reasoning"), slowSink));
            Thread.sleep(100);
            assertThat(gateway.inFlight("a-thinker")).isEqualTo(1);

            // Asked for reasoning while the only thinker is full: nobody else may answer.
            assertThatThrownBy(() -> gateway.routeStream(ask(), needs("reasoning"), new RecordingSink()))
                    .isInstanceOf(CircuitOpenException.class);
            // Without the requirement the stream moves to the other provider.
            RecordingSink other = new RecordingSink();
            GatewayResult fallback = gateway.routeStream(ask(), RouteOptions.of(null), other);

            assertThat(fallback.provider()).isEqualTo("b-talker");
            assertThat(first.get().provider()).isEqualTo("a-thinker");
            assertThat(gateway.inFlight("a-thinker")).isZero();
        }
    }

    @Test
    void costUsdUsesTheAnsweringProvidersPrices() {
        MockProvider priced = mock("priced", 0, 0.0, "chat", 0, 0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), priced)) {

            assertThat(gateway.costUsd("priced", new Usage(1_000_000, 500_000, false))).isEqualTo(2.0);
            assertThat(gateway.costUsd("nobody", new Usage(1_000_000, 500_000, false))).isZero();
        }
    }
}
