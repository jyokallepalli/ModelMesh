package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.Completion;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.StreamInterruptedException;
import com.jyoka.modelmesh.resilience.CircuitBreaker;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Streaming through the gateway: provider choice, failover before the first piece, and what happens after it. */
class GatewayStreamTest {

    /** Counts how many times it was asked to stream. */
    private static class CountingMock extends MockProvider {
        final AtomicInteger streams = new AtomicInteger();

        CountingMock(String name, long latencyMs, double cost) {
            super(name, latencyMs, 0.0, cost);
        }

        @Override
        public Completion stream(ChatRequest request, Consumer<String> onDelta) {
            streams.incrementAndGet();
            return super.stream(request, onDelta);
        }
    }

    private final CountingMock a = new CountingMock("a-prov", 0, 1.0);
    private final CountingMock b = new CountingMock("b-prov", 0, 0.5);
    private final Metrics metrics = new Metrics();

    GatewayStreamTest() {
        a.setChunkDelayMs(0);
        b.setChunkDelayMs(0);
    }

    private Gateway gateway(ResilientCaller caller, int breakerThreshold) {
        Router router = new Router(List.of(a, b), "round-robin");
        return new Gateway(router, caller, new CircuitBreakers(breakerThreshold, 60_000), metrics);
    }

    private static ChatRequest ask() {
        return new ChatRequest("tell me one two three", "c");
    }

    @Test
    void streamsFromThePreferredProvider() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10); Gateway gateway = gateway(caller, 5)) {
            RecordingSink sink = new RecordingSink();

            GatewayResult result = gateway.stream(ask(), null, sink);

            assertThat(result.provider()).isEqualTo("a-prov");
            assertThat(result.failovers()).isEqualTo(0);
            assertThat(result.attempts()).isEqualTo(1);
            assertThat(sink.starts).isEqualTo(List.of("a-prov/mock"));
            assertThat(sink.text()).isEqualTo("[a-prov] echo: tell me one two three");
            assertThat(sink.deltaCount()).isGreaterThan(3);
            assertThat(result.text()).isEqualTo(sink.text());
            assertThat(result.completion().usage().estimated()).isTrue();
            assertThat(metrics.providerCallCounts().get("a-prov").get("success")).isEqualTo(1L);
        }
    }

    @Test
    void routeByCostPicksTheCheaperProviderFirst() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10); Gateway gateway = gateway(caller, 5)) {
            RecordingSink sink = new RecordingSink();

            GatewayResult result = gateway.stream(ask(), "cost", sink);

            assertThat(result.provider()).isEqualTo("b-prov");
            assertThat(result.failovers()).isEqualTo(0);
        }
    }

    @Test
    void failsOverQuietlyWhenTheFirstProviderFailsBeforeSendingAnything() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10); Gateway gateway = gateway(caller, 5)) {
            a.setFailureRate(1.0);
            RecordingSink sink = new RecordingSink();

            GatewayResult result = gateway.stream(ask(), null, sink);

            assertThat(result.provider()).isEqualTo("b-prov");
            assertThat(result.failovers()).isEqualTo(1);
            assertThat(sink.starts).isEqualTo(List.of("b-prov/mock")); // the client never saw a-prov
            assertThat(sink.text()).isEqualTo("[b-prov] echo: tell me one two three");
            assertThat(metrics.providerCallCounts().get("a-prov").get("failure")).isEqualTo(1L);
            assertThat(metrics.providerCallCounts().get("b-prov").get("success")).isEqualTo(1L);
        }
    }

    @Test
    void aStreamCutHalfWayCannotFailOver() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10); Gateway gateway = gateway(caller, 5)) {
            a.setCutStreamAfter(2);
            RecordingSink sink = new RecordingSink();

            assertThatThrownBy(() -> gateway.stream(ask(), null, sink))
                    .isInstanceOf(StreamInterruptedException.class)
                    .hasMessageContaining("cut");

            assertThat(sink.starts).isEqualTo(List.of("a-prov/mock"));
            assertThat(sink.deltaCount()).isEqualTo(2);
            assertThat(b.streams.get()).isEqualTo(0); // no switch to another provider mid-answer
            assertThat(metrics.providerCallCounts().get("a-prov").get("failure")).isEqualTo(1L);
        }
    }

    @Test
    void failedStreamsFeedTheCircuitBreakerSoItOpens() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            CircuitBreakers breakers = new CircuitBreakers(2, 60_000);
            Router router = new Router(List.of(a, b), "round-robin");
            try (Gateway gateway = new Gateway(router, caller, breakers, metrics)) {
                a.setFailureRate(1.0);

                // "latency" routing keeps a-prov first (it has no recorded latency), so it is tried each time
                gateway.stream(ask(), "latency", new RecordingSink());
                gateway.stream(ask(), "latency", new RecordingSink());
                assertThat(breakers.stateOf("a-prov")).isEqualTo(CircuitBreaker.State.OPEN);
                assertThat(a.streams.get()).isEqualTo(2);

                GatewayResult third = gateway.stream(ask(), "latency", new RecordingSink());

                assertThat(third.provider()).isEqualTo("b-prov");
                assertThat(a.streams.get()).isEqualTo(2); // not asked again: its circuit is open
            }
        }
    }

    @Test
    void anOpenCircuitIsSkippedAtOnce() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            CircuitBreakers breakers = new CircuitBreakers(2, 60_000);
            Router router = new Router(List.of(a, b), "round-robin");
            try (Gateway gateway = new Gateway(router, caller, breakers, metrics)) {
                CircuitBreaker breaker = breakers.forProvider("a-prov");
                breaker.recordFailure();
                breaker.recordFailure(); // open

                GatewayResult result = gateway.stream(ask(), null, new RecordingSink());

                assertThat(result.provider()).isEqualTo("b-prov");
                assertThat(result.failovers()).isEqualTo(1);
                assertThat(a.streams.get()).isEqualTo(0);
                assertThat(metrics.providerCallCounts().get("a-prov").get("circuit_open")).isEqualTo(1L);
            }
        }
    }

    @Test
    void aProviderThatSendsNothingForTooLongIsPassedOver() {
        try (ResilientCaller caller = new ResilientCaller(150, 3, 1, 10)) {
            CountingMock slow = new CountingMock("a-prov", 5000, 1.0);
            Router router = new Router(List.of(slow, b), "round-robin");
            try (Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics)) {
                RecordingSink sink = new RecordingSink();
                long start = System.nanoTime();

                GatewayResult result = gateway.stream(ask(), null, sink);

                long ms = (System.nanoTime() - start) / 1_000_000;
                assertThat(result.provider()).isEqualTo("b-prov");
                assertThat(result.failovers()).isEqualTo(1);
                assertThat(sink.starts).isEqualTo(List.of("b-prov/mock"));
                assertThat(ms).isLessThan(2500L);
            }
        }
    }

    @Test
    void aStreamThatStallsAfterTheFirstPieceIsInterruptedAndLatePiecesAreDropped() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(150, 3, 1, 10); Gateway gateway = gateway(caller, 5)) {
            a.setChunkDelayMs(2000); // the second piece would come 2 s after the first
            RecordingSink sink = new RecordingSink();

            assertThatThrownBy(() -> gateway.stream(ask(), null, sink))
                    .isInstanceOf(StreamInterruptedException.class)
                    .hasMessageContaining("timed out");

            int seen = sink.deltaCount();
            assertThat(seen).isEqualTo(1);
            Thread.sleep(300);
            assertThat(sink.deltaCount()).isEqualTo(seen);
            assertThat(b.streams.get()).isEqualTo(0);
        }
    }

    @Test
    void whenEveryProviderFailsBeforeSendingNothingIsStartedAndTheErrorSaysWhy() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10); Gateway gateway = gateway(caller, 5)) {
            a.setFailureRate(1.0);
            b.setFailureRate(1.0);
            RecordingSink sink = new RecordingSink();

            assertThatThrownBy(() -> gateway.stream(ask(), null, sink))
                    .isInstanceOf(ProviderException.class)
                    .hasMessageContaining("all providers failed")
                    .hasMessageContaining("a-prov")
                    .hasMessageContaining("b-prov");
            assertThat(sink.started()).isFalse();
        }
    }

    @Test
    void whenEveryCircuitIsOpenTheErrorIsCircuitOpen() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            CircuitBreakers breakers = new CircuitBreakers(1, 60_000);
            Router router = new Router(List.of(a, b), "round-robin");
            try (Gateway gateway = new Gateway(router, caller, breakers, metrics)) {
                breakers.forProvider("a-prov").recordFailure();
                breakers.forProvider("b-prov").recordFailure();

                assertThatThrownBy(() -> gateway.stream(ask(), null, new RecordingSink()))
                        .isInstanceOf(CircuitOpenException.class);
            }
        }
    }
}
