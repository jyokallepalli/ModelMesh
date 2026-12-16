package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import org.junit.jupiter.api.Test;

class GatewayHedgeTest {

    private static final ChatRequest REQUEST = new ChatRequest("hello", null);

    /** Sleeps for delayMs, then answers or fails. */
    private static class Delayed implements Provider {
        private final String name;
        private final long delayMs;
        private final boolean fails;

        Delayed(String name, long delayMs, boolean fails) {
            this.name = name;
            this.delayMs = delayMs;
            this.fails = fails;
        }

        public String name() {
            return name;
        }

        public String chat(ChatRequest request) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (fails) {
                throw new ProviderException(name + " failed");
            }
            return "ok from " + name;
        }
    }

    private final Metrics metrics = new Metrics();

    private Gateway gateway(ResilientCaller caller, long hedgeMs, Provider a, Provider b) {
        return new Gateway(new Router(List.of(a, b), "round-robin"), caller,
                new CircuitBreakers(100, 60_000), metrics, hedgeMs);
    }

    @Test
    void withoutHedgingASlowProviderMakesTheRequestWait() {
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, 0, new Delayed("mock-a", 300, false), new Delayed("mock-b", 10, false));

            long start = System.nanoTime();
            GatewayResult result = gateway.handle(REQUEST, null);
            long ms = (System.nanoTime() - start) / 1_000_000;

            assertThat(result.provider()).isEqualTo("mock-a");
            assertThat(ms).isGreaterThanOrEqualTo(300);
            assertThat(metrics.hedgesFired()).isZero();
        }
    }

    @Test
    void aSlowPreferredProviderIsBeatenByTheHedge() {
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, 50, new Delayed("mock-a", 500, false), new Delayed("mock-b", 20, false));

            long start = System.nanoTime();
            GatewayResult result = gateway.handle(REQUEST, null);
            long ms = (System.nanoTime() - start) / 1_000_000;

            assertThat(result.provider()).isEqualTo("mock-b");
            assertThat(ms).isLessThan(400);
            assertThat(metrics.hedgesFired()).isEqualTo(1);
            assertThat(metrics.hedgesWon()).isEqualTo(1);
        }
    }

    @Test
    void noHedgeIsSentWhenThePreferredProviderIsFastEnough() {
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, 200, new Delayed("mock-a", 10, false), new Delayed("mock-b", 10, false));

            GatewayResult result = gateway.handle(REQUEST, null);

            assertThat(result.provider()).isEqualTo("mock-a");
            assertThat(metrics.hedgesFired()).isZero();
        }
    }

    @Test
    void theHedgeIsFiredButThePreferredProviderCanStillWin() {
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, 30, new Delayed("mock-a", 100, false), new Delayed("mock-b", 600, false));

            GatewayResult result = gateway.handle(REQUEST, null);

            assertThat(result.provider()).isEqualTo("mock-a");
            assertThat(metrics.hedgesFired()).isEqualTo(1);
            assertThat(metrics.hedgesWon()).isZero();
        }
    }

    @Test
    void aFastFailureFailsOverWithoutFiringAHedge() {
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, 200, new Delayed("mock-a", 5, true), new Delayed("mock-b", 5, false));

            GatewayResult result = gateway.handle(REQUEST, null);

            assertThat(result.provider()).isEqualTo("mock-b");
            assertThat(result.failovers()).isEqualTo(1);
            assertThat(metrics.hedgesFired()).isZero();
        }
    }

    @Test
    void failsWhenBothProvidersFailAfterTheHedgeWasFired() {
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, 20, new Delayed("mock-a", 100, true), new Delayed("mock-b", 100, true));

            assertThatThrownBy(() -> gateway.handle(REQUEST, null))
                    .isInstanceOf(ProviderException.class)
                    .hasMessageContaining("all providers failed")
                    .hasMessageContaining("mock-a")
                    .hasMessageContaining("mock-b");
            assertThat(metrics.hedgesFired()).isEqualTo(1);
        }
    }

    @Test
    void hedgingCanBeSwitchedOnAndOffAtRuntime() {
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, 0, new Delayed("mock-a", 300, false), new Delayed("mock-b", 10, false));

            gateway.setHedgeDelayMs(40);
            assertThat(gateway.hedgeDelayMs()).isEqualTo(40);
            assertThat(gateway.handle(REQUEST, null).provider()).isEqualTo("mock-b");

            gateway.setHedgeDelayMs(-5);
            assertThat(gateway.hedgeDelayMs()).isZero();
        }
    }
}
