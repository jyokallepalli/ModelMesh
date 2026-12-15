package com.jyoka.modelmesh.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ResilientCallerTest {

    private static final ChatRequest REQUEST = new ChatRequest("hello", "client-1");

    /** Fails the first {@code failures} calls, then answers. */
    private static class FlakyProvider implements Provider {
        final AtomicInteger calls = new AtomicInteger();
        private final int failures;

        FlakyProvider(int failures) {
            this.failures = failures;
        }

        public String name() {
            return "flaky";
        }

        public String chat(ChatRequest request) {
            if (calls.incrementAndGet() <= failures) {
                throw new ProviderException("flaky failed");
            }
            return "ok";
        }
    }

    /** Sleeps {@code slowMs} on the first {@code slowCalls} calls, then answers at once. */
    private static class SlowProvider implements Provider {
        final AtomicInteger calls = new AtomicInteger();
        private final long slowMs;
        private final int slowCalls;

        SlowProvider(long slowMs, int slowCalls) {
            this.slowMs = slowMs;
            this.slowCalls = slowCalls;
        }

        public String name() {
            return "slow";
        }

        public String chat(ChatRequest request) {
            if (calls.incrementAndGet() <= slowCalls) {
                try {
                    Thread.sleep(slowMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ProviderException("interrupted");
                }
            }
            return "ok";
        }
    }

    @Test
    void succeedsFirstTryWithOneAttempt() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            CallResult result = caller.call(new FlakyProvider(0), REQUEST);

            assertThat(result.text()).isEqualTo("ok");
            assertThat(result.attempts()).isEqualTo(1);
        }
    }

    @Test
    void retriesUntilSuccess() {
        FlakyProvider provider = new FlakyProvider(2);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            CallResult result = caller.call(provider, REQUEST);

            assertThat(result.text()).isEqualTo("ok");
            assertThat(result.attempts()).isEqualTo(3);
            assertThat(provider.calls.get()).isEqualTo(3);
        }
    }

    @Test
    void givesUpAfterMaxAttempts() {
        FlakyProvider provider = new FlakyProvider(100);
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            assertThatThrownBy(() -> caller.call(provider, REQUEST))
                    .isInstanceOf(ProviderException.class)
                    .isNotInstanceOf(ProviderTimeoutException.class)
                    .hasMessageContaining("after 3 attempts");
            assertThat(provider.calls.get()).isEqualTo(3);
        }
    }

    @Test
    void timesOutASlowProvider() {
        SlowProvider provider = new SlowProvider(2000, 100);
        try (ResilientCaller caller = new ResilientCaller(50, 1, 1, 10)) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> caller.call(provider, REQUEST))
                    .isInstanceOf(ProviderTimeoutException.class);

            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertThat(elapsedMs).isLessThan(1500);
        }
    }

    @Test
    void retriesAfterATimeout() {
        SlowProvider provider = new SlowProvider(2000, 1);
        try (ResilientCaller caller = new ResilientCaller(50, 3, 1, 10)) {
            CallResult result = caller.call(provider, REQUEST);

            assertThat(result.text()).isEqualTo("ok");
            assertThat(result.attempts()).isEqualTo(2);
        }
    }

    @Test
    void backoffWaitsBetweenAttempts() {
        FlakyProvider provider = new FlakyProvider(100);
        // waits before retries 1 and 2: at least 15ms and 30ms
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 30, 1000)) {
            long start = System.nanoTime();

            assertThatThrownBy(() -> caller.call(provider, REQUEST))
                    .isInstanceOf(ProviderException.class);

            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertThat(elapsedMs).isGreaterThanOrEqualTo(40);
        }
    }
}
