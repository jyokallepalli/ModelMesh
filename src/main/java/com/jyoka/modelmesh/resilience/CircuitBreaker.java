package com.jyoka.modelmesh.resilience;

import java.util.function.LongSupplier;

/**
 * Circuit breaker for one provider.
 *
 * CLOSED: calls flow; consecutive failures are counted.
 * OPEN: after failureThreshold consecutive failures, calls are rejected for openMs.
 * HALF_OPEN: after openMs, exactly one trial call is allowed. If it succeeds the
 * circuit closes; if it fails the circuit opens again for another openMs.
 */
public class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final long openNanos;
    private final LongSupplier nanoClock;

    private State state = State.CLOSED;
    private int failures;
    private long openedAt;
    private boolean trialInFlight;

    public CircuitBreaker(int failureThreshold, long openMs) {
        this(failureThreshold, openMs, System::nanoTime);
    }

    /** The clock is injectable so tests do not have to sleep. */
    public CircuitBreaker(int failureThreshold, long openMs, LongSupplier nanoClock) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openNanos = openMs * 1_000_000L;
        this.nanoClock = nanoClock;
    }

    /** Ask before every call. A true answer in HALF_OPEN hands out the single trial permit. */
    public synchronized boolean allowRequest() {
        if (state == State.CLOSED) {
            return true;
        }
        if (state == State.OPEN) {
            if (nanoClock.getAsLong() - openedAt >= openNanos) {
                state = State.HALF_OPEN;
                trialInFlight = true;
                return true;
            }
            return false;
        }
        if (!trialInFlight) {
            trialInFlight = true;
            return true;
        }
        return false;
    }

    public synchronized void recordSuccess() {
        if (state == State.OPEN) {
            return; // late result from a call that started before the circuit opened
        }
        failures = 0;
        trialInFlight = false;
        state = State.CLOSED;
    }

    public synchronized void recordFailure() {
        if (state == State.HALF_OPEN) {
            trip();
        } else if (state == State.CLOSED && ++failures >= failureThreshold) {
            trip();
        }
    }

    public synchronized State state() {
        return state;
    }

    private void trip() {
        state = State.OPEN;
        openedAt = nanoClock.getAsLong();
        trialInFlight = false;
        failures = 0;
    }
}
