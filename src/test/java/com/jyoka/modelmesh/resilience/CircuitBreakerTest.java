package com.jyoka.modelmesh.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.resilience.CircuitBreaker.State;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {

    private final AtomicLong nowNanos = new AtomicLong();

    private CircuitBreaker breaker(int threshold, long openMs) {
        return new CircuitBreaker(threshold, openMs, nowNanos::get);
    }

    private void advanceMs(long ms) {
        nowNanos.addAndGet(ms * 1_000_000L);
    }

    @Test
    void staysClosedBelowTheFailureThreshold() {
        CircuitBreaker breaker = breaker(3, 1000);

        breaker.recordFailure();
        breaker.recordFailure();

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.allowRequest()).isTrue();
    }

    @Test
    void opensAfterThresholdConsecutiveFailures() {
        CircuitBreaker breaker = breaker(3, 1000);

        breaker.recordFailure();
        breaker.recordFailure();
        breaker.recordFailure();

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        assertThat(breaker.allowRequest()).isFalse();
    }

    @Test
    void aSuccessResetsTheFailureCount() {
        CircuitBreaker breaker = breaker(3, 1000);

        breaker.recordFailure();
        breaker.recordFailure();
        breaker.recordSuccess();
        breaker.recordFailure();
        breaker.recordFailure();

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void staysOpenUntilTheCooldownPasses() {
        CircuitBreaker breaker = breaker(1, 1000);
        breaker.recordFailure();

        advanceMs(999);

        assertThat(breaker.allowRequest()).isFalse();
        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }

    @Test
    void allowsExactlyOneTrialCallAfterTheCooldown() {
        CircuitBreaker breaker = breaker(1, 1000);
        breaker.recordFailure();
        advanceMs(1000);

        assertThat(breaker.allowRequest()).isTrue();
        assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
        assertThat(breaker.allowRequest()).isFalse();
    }

    @Test
    void aSuccessfulTrialClosesTheCircuit() {
        CircuitBreaker breaker = breaker(1, 1000);
        breaker.recordFailure();
        advanceMs(1000);
        breaker.allowRequest();

        breaker.recordSuccess();

        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        assertThat(breaker.allowRequest()).isTrue();
    }

    @Test
    void aFailedTrialReopensTheCircuitForAnotherCooldown() {
        CircuitBreaker breaker = breaker(1, 1000);
        breaker.recordFailure();
        advanceMs(1000);
        breaker.allowRequest();

        breaker.recordFailure();

        assertThat(breaker.state()).isEqualTo(State.OPEN);
        advanceMs(999);
        assertThat(breaker.allowRequest()).isFalse();
        advanceMs(1);
        assertThat(breaker.allowRequest()).isTrue();
    }

    @Test
    void aLateSuccessWhileOpenDoesNotCloseTheCircuit() {
        CircuitBreaker breaker = breaker(1, 1000);
        breaker.recordFailure();

        breaker.recordSuccess();

        assertThat(breaker.state()).isEqualTo(State.OPEN);
    }
}
