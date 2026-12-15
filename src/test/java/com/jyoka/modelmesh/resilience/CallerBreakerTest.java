package com.jyoka.modelmesh.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CallerBreakerTest {

    private static final ChatRequest REQUEST = new ChatRequest("hello", null);

    private static class CountingProvider implements Provider {
        final AtomicInteger calls = new AtomicInteger();
        private final boolean fails;

        CountingProvider(boolean fails) {
            this.fails = fails;
        }

        public String name() {
            return "counting";
        }

        public String chat(ChatRequest request) {
            calls.incrementAndGet();
            if (fails) {
                throw new ProviderException("down");
            }
            return "ok";
        }
    }

    @Test
    void stopsRetryingAsSoonAsTheCircuitOpens() {
        CountingProvider provider = new CountingProvider(true);
        CircuitBreaker breaker = new CircuitBreaker(2, 60_000);
        try (ResilientCaller caller = new ResilientCaller(1000, 5, 1, 10)) {
            assertThatThrownBy(() -> caller.call(provider, REQUEST, breaker))
                    .isInstanceOf(CircuitOpenException.class);

            // 5 attempts were allowed, but the circuit opened after 2 failures
            assertThat(provider.calls.get()).isEqualTo(2);
        }
    }

    @Test
    void rejectsAtOnceWithoutCallingAnOpenCircuit() {
        CountingProvider provider = new CountingProvider(false);
        CircuitBreaker breaker = new CircuitBreaker(1, 60_000);
        breaker.recordFailure();
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            assertThatThrownBy(() -> caller.call(provider, REQUEST, breaker))
                    .isInstanceOf(CircuitOpenException.class);

            assertThat(provider.calls.get()).isZero();
        }
    }

    @Test
    void successfulCallsKeepTheCircuitClosed() {
        CountingProvider provider = new CountingProvider(false);
        CircuitBreaker breaker = new CircuitBreaker(2, 60_000);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            for (int i = 0; i < 5; i++) {
                assertThat(caller.call(provider, REQUEST, breaker).text()).isEqualTo("ok");
            }

            assertThat(breaker.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }
}
