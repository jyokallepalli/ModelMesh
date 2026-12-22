package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.DeadlineExceededException;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.provider.StreamInterruptedException;
import com.jyoka.modelmesh.resilience.CircuitBreaker;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The deadline for the whole request: attempts, retries, failover and streaming all stop when it is reached. */
class GatewayDeadlineTest {

    /** Counts how many calls reached it. */
    private static class CountingMock extends MockProvider {
        final AtomicInteger calls = new AtomicInteger();

        CountingMock(String name, long latencyMs, double failureRate) {
            super(name, latencyMs, failureRate, 1.0);
        }

        @Override
        public String chat(ChatRequest request) {
            calls.incrementAndGet();
            return super.chat(request);
        }
    }

    private final Metrics metrics = new Metrics();

    private static RouteOptions within(long ms) {
        return new RouteOptions(null, java.util.Set.of(), null, ms, null);
    }

    private static ChatRequest ask() {
        return new ChatRequest("one two three four five six seven eight nine ten", "c");
    }

    private Gateway gateway(ResilientCaller caller, CircuitBreakers breakers, long defaultMs, long maxMs,
                            MockProvider... providers) {
        Router router = new Router(List.of(providers), "round-robin");
        return new Gateway(router, caller, breakers, metrics, 0, defaultMs, maxMs);
    }

    @Test
    void aRequestThatFinishesInTimeIsUnaffected() {
        CountingMock slow = new CountingMock("slow", 50, 0.0);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 0, slow)) {

            GatewayResult result = gateway.route(ask(), within(2000));

            assertThat(result.provider()).isEqualTo("slow");
            assertThat(result.failovers()).isZero();
        }
    }

    @Test
    void aDeadlineShorterThanTheProviderFailsFastWithTheDeadlineMessage() {
        CountingMock slow = new CountingMock("slow", 600, 0.0);
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 0, slow)) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> gateway.route(ask(), within(100)))
                    .isInstanceOf(DeadlineExceededException.class)
                    .isInstanceOf(ProviderTimeoutException.class)
                    .hasMessageContaining("request deadline of 100 ms exceeded");

            long ms = (System.nanoTime() - start) / 1_000_000;
            assertThat(ms).isLessThan(450);
            assertThat(slow.calls.get()).isEqualTo(1);
        }
    }

    @Test
    void aDeadlineIsNotTheProvidersFaultSoTheCircuitBreakerStaysClosed() {
        CountingMock slow = new CountingMock("slow", 300, 0.0);
        CircuitBreakers breakers = new CircuitBreakers(2, 60_000);
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, breakers, 0, 0, slow)) {

            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> gateway.route(ask(), within(50))).isInstanceOf(DeadlineExceededException.class);
            }

            assertThat(breakers.stateOf("slow")).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(metrics.providerCallCounts().get("slow")).containsEntry("deadline", 5L);
            assertThat(metrics.providerCallCounts().get("slow").getOrDefault("failure", 0L)).isZero();
        }
    }

    @Test
    void aGenuineProviderTimeoutStillCountsAgainstTheBreakerWhenTheDeadlineIsLooser() {
        CountingMock slow = new CountingMock("slow", 400, 0.0);
        CircuitBreakers breakers = new CircuitBreakers(2, 60_000);
        try (ResilientCaller caller = new ResilientCaller(50, 1, 1, 10);
             Gateway gateway = gateway(caller, breakers, 0, 0, slow)) {

            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> gateway.route(ask(), within(5000)))
                        .isInstanceOf(ProviderTimeoutException.class)
                        .isNotInstanceOf(DeadlineExceededException.class);
            }

            assertThat(breakers.stateOf("slow")).isEqualTo(CircuitBreaker.State.OPEN);
        }
    }

    @Test
    void anExpiredDeadlineStopsFailoverToTheNextProvider() {
        CountingMock first = new CountingMock("a-first", 400, 0.0);
        CountingMock second = new CountingMock("b-second", 0, 0.0);
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 0, first, second)) {

            assertThatThrownBy(() -> gateway.route(ask(), within(100))).isInstanceOf(DeadlineExceededException.class);

            assertThat(second.calls.get()).isZero();
        }
    }

    @Test
    void failoverStillWorksInsideTheDeadline() {
        CountingMock broken = new CountingMock("a-broken", 0, 1.0);
        CountingMock good = new CountingMock("b-good", 0, 0.0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 0, broken, good)) {

            GatewayResult result = gateway.route(ask(), within(3000));

            assertThat(result.provider()).isEqualTo("b-good");
            assertThat(result.failovers()).isEqualTo(1);
        }
    }

    @Test
    void retriesAndBackoffStopWhenTheDeadlineIsReached() {
        CountingMock broken = new CountingMock("broken", 0, 1.0);
        // 10 attempts with 200 ms+ backoffs would take many seconds without a deadline.
        try (ResilientCaller caller = new ResilientCaller(1000, 10, 200, 5000);
             Gateway gateway = gateway(caller, new CircuitBreakers(100, 60_000), 0, 0, broken)) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> gateway.route(ask(), within(300))).isInstanceOf(DeadlineExceededException.class);

            long ms = (System.nanoTime() - start) / 1_000_000;
            assertThat(ms).isLessThan(900);
            assertThat(broken.calls.get()).isLessThan(10);
        }
    }

    @Test
    void theDefaultDeadlineAppliesWhenARequestAsksForNone() {
        CountingMock slow = new CountingMock("slow", 400, 0.0);
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 100, 0, slow)) {

            assertThatThrownBy(() -> gateway.route(ask(), RouteOptions.of(null)))
                    .isInstanceOf(DeadlineExceededException.class)
                    .hasMessageContaining("100 ms");
            // a request may ask for more than the default
            assertThat(gateway.route(ask(), within(3000)).provider()).isEqualTo("slow");
        }
    }

    @Test
    void theCeilingCapsWhatARequestMayAskFor() {
        CountingMock slow = new CountingMock("slow", 400, 0.0);
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 100, slow)) {

            assertThatThrownBy(() -> gateway.route(ask(), within(60_000)))
                    .isInstanceOf(DeadlineExceededException.class).hasMessageContaining("100 ms");
            // the ceiling applies even to a request that asked for no limit at all
            assertThatThrownBy(() -> gateway.route(ask(), RouteOptions.of(null)))
                    .isInstanceOf(DeadlineExceededException.class);
        }
    }

    @Test
    void withNoDefaultAndNoCeilingARequestWithoutADeadlineIsNeverCutShort() {
        CountingMock slow = new CountingMock("slow", 150, 0.0);
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 0, slow)) {

            assertThat(gateway.route(ask(), RouteOptions.of(null)).provider()).isEqualTo("slow");
        }
    }

    @Test
    void aDeadlineBeforeTheFirstPieceOfAStreamIsAGatewayTimeoutAndNothingIsSent() {
        CountingMock slow = new CountingMock("slow", 500, 0.0);
        slow.setChunkDelayMs(0);
        RecordingSink sink = new RecordingSink();
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 0, slow)) {

            assertThatThrownBy(() -> gateway.routeStream(ask(), within(100), sink))
                    .isInstanceOf(DeadlineExceededException.class)
                    .isNotInstanceOf(StreamInterruptedException.class);

            assertThat(sink.started()).isFalse();
        }
    }

    @Test
    void aDeadlineInTheMiddleOfAStreamInterruptsItAndSparesTheBreaker() {
        CountingMock steady = new CountingMock("steady", 0, 0.0);
        steady.setChunkDelayMs(80);
        CircuitBreakers breakers = new CircuitBreakers(1, 60_000);
        RecordingSink sink = new RecordingSink();
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, breakers, 0, 0, steady)) {

            assertThatThrownBy(() -> gateway.routeStream(ask(), within(200), sink))
                    .isInstanceOf(StreamInterruptedException.class)
                    .hasMessageContaining("request deadline of 200 ms exceeded");

            assertThat(sink.started()).isTrue();
            assertThat(sink.deltaCount()).isGreaterThan(0);
            assertThat(breakers.stateOf("steady")).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }

    @Test
    void aStreamThatFinishesInsideItsDeadlineIsComplete() {
        CountingMock quick = new CountingMock("quick", 0, 0.0);
        quick.setChunkDelayMs(0);
        RecordingSink sink = new RecordingSink();
        try (ResilientCaller caller = new ResilientCaller(5000, 3, 1, 10);
             Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), 0, 0, quick)) {

            GatewayResult result = gateway.routeStream(ask(), within(2000), sink);

            assertThat(sink.text()).isEqualTo(result.text());
        }
    }
}
