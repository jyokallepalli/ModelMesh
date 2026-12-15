package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.resilience.CircuitBreaker;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GatewayTest {

    private static final ChatRequest REQUEST = new ChatRequest("hello", null);

    /** A provider that can be switched down and up, and counts its calls. */
    private static class SwitchableProvider implements Provider {
        final AtomicInteger calls = new AtomicInteger();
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
            calls.incrementAndGet();
            if (down.get()) {
                throw new ProviderException(name + " is down");
            }
            return "ok from " + name;
        }
    }

    private static Gateway gateway(ResilientCaller caller, CircuitBreakers breakers,
                                   SwitchableProvider a, SwitchableProvider b) {
        return new Gateway(new Router(List.of(a, b), "round-robin"), caller, breakers);
    }

    @Test
    void answersFromThePreferredProviderWhenHealthy() {
        SwitchableProvider a = new SwitchableProvider("mock-a", false);
        SwitchableProvider b = new SwitchableProvider("mock-b", false);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), a, b);

            GatewayResult result = gateway.handle(REQUEST, null);

            assertThat(result.provider()).isEqualTo("mock-a");
            assertThat(result.failovers()).isZero();
            assertThat(result.attempts()).isEqualTo(1);
        }
    }

    @Test
    void failsOverToTheOtherProviderWhenTheFirstIsDown() {
        SwitchableProvider a = new SwitchableProvider("mock-a", true);
        SwitchableProvider b = new SwitchableProvider("mock-b", false);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), a, b);

            // round-robin prefers mock-a first
            GatewayResult result = gateway.handle(REQUEST, null);

            assertThat(result.provider()).isEqualTo("mock-b");
            assertThat(result.failovers()).isEqualTo(1);
            assertThat(a.calls.get()).isEqualTo(3); // retried 3 times before giving up on it
        }
    }

    @Test
    void everyRequestSucceedsWhileOneProviderIsDown() {
        SwitchableProvider a = new SwitchableProvider("mock-a", true);
        SwitchableProvider b = new SwitchableProvider("mock-b", false);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Gateway gateway = gateway(caller, new CircuitBreakers(5, 60_000), a, b);

            for (int i = 0; i < 20; i++) {
                assertThat(gateway.handle(REQUEST, null).provider()).isEqualTo("mock-b");
            }
        }
    }

    @Test
    void stopsCallingADownProviderOnceItsCircuitOpens() {
        SwitchableProvider a = new SwitchableProvider("mock-a", true);
        SwitchableProvider b = new SwitchableProvider("mock-b", false);
        CircuitBreakers breakers = new CircuitBreakers(3, 60_000);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Gateway gateway = gateway(caller, breakers, a, b);

            for (int i = 0; i < 20; i++) {
                gateway.handle(REQUEST, null);
            }

            // 3 failed attempts opened the circuit; after that mock-a is never called
            assertThat(a.calls.get()).isEqualTo(3);
            assertThat(breakers.stateOf("mock-a")).isEqualTo(CircuitBreaker.State.OPEN);
        }
    }

    @Test
    void usesTheProviderAgainAfterItRecovers() throws InterruptedException {
        SwitchableProvider a = new SwitchableProvider("mock-a", true);
        SwitchableProvider b = new SwitchableProvider("mock-b", false);
        CircuitBreakers breakers = new CircuitBreakers(3, 50);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Gateway gateway = gateway(caller, breakers, a, b);
            gateway.handle(REQUEST, null); // trips the circuit for mock-a
            assertThat(breakers.stateOf("mock-a")).isEqualTo(CircuitBreaker.State.OPEN);

            a.down.set(false);
            Thread.sleep(80); // longer than the 50 ms cooldown

            boolean mockAAnswered = false;
            for (int i = 0; i < 6; i++) {
                if (gateway.handle(REQUEST, null).provider().equals("mock-a")) {
                    mockAAnswered = true;
                }
            }

            assertThat(mockAAnswered).isTrue();
            assertThat(breakers.stateOf("mock-a")).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }

    @Test
    void failsWhenEveryProviderIsDown() {
        SwitchableProvider a = new SwitchableProvider("mock-a", true);
        SwitchableProvider b = new SwitchableProvider("mock-b", true);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Gateway gateway = gateway(caller, new CircuitBreakers(100, 60_000), a, b);

            assertThatThrownBy(() -> gateway.handle(REQUEST, null))
                    .isInstanceOf(ProviderException.class)
                    .isNotInstanceOf(CircuitOpenException.class)
                    .hasMessageContaining("all providers failed");
        }
    }

    @Test
    void reportsCircuitOpenWhenEveryCircuitIsAlreadyOpen() {
        SwitchableProvider a = new SwitchableProvider("mock-a", true);
        SwitchableProvider b = new SwitchableProvider("mock-b", true);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Gateway gateway = gateway(caller, new CircuitBreakers(1, 60_000), a, b);
            assertThatThrownBy(() -> gateway.handle(REQUEST, null))
                    .isInstanceOf(ProviderException.class); // both fail once and open

            assertThatThrownBy(() -> gateway.handle(REQUEST, null))
                    .isInstanceOf(CircuitOpenException.class);
            assertThat(a.calls.get()).isEqualTo(1);
            assertThat(b.calls.get()).isEqualTo(1);
        }
    }
}
