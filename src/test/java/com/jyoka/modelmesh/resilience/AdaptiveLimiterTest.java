package com.jyoka.modelmesh.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The limit rules, with a clock the test controls. */
class AdaptiveLimiterTest {

    private final AtomicLong clock = new AtomicLong(1_000_000);

    private AdaptiveLimiter limiter(double initial, double min, double max) {
        return new AdaptiveLimiter(new AdaptiveLimiter.Config(initial, min, max, 1.5, 0.9, 10_000), clock::get);
    }

    /** n calls taken and finished one after another, each taking rttMs. */
    private void finish(AdaptiveLimiter l, int calls, long rttMs) {
        for (int i = 0; i < calls; i++) {
            assertThat(l.tryAcquire()).isTrue();
            clock.addAndGet(rttMs);
            l.onSuccess(rttMs);
        }
    }

    @Test
    void admitsUpToTheLimitAndRefusesTheRest() {
        AdaptiveLimiter l = limiter(3, 1, 10);

        assertThat(l.tryAcquire()).isTrue();
        assertThat(l.tryAcquire()).isTrue();
        assertThat(l.tryAcquire()).isTrue();
        assertThat(l.tryAcquire()).isFalse();
        assertThat(l.tryAcquire()).isFalse();

        assertThat(l.inFlight()).isEqualTo(3);
        assertThat(l.rejected()).isEqualTo(2);
        l.release();
        assertThat(l.tryAcquire()).isTrue();
    }

    @Test
    void releaseNeverGoesBelowZero() {
        AdaptiveLimiter l = limiter(2, 1, 10);

        l.release();
        l.release();

        assertThat(l.inFlight()).isZero();
        assertThat(l.tryAcquire()).isTrue();
    }

    @Test
    void fastCallsWhileTheLimitIsInUseRaiseItSlowly() {
        AdaptiveLimiter l = limiter(4, 1, 100);
        // keep 3 of 4 slots busy so the limit counts as "in use"
        l.tryAcquire();
        l.tryAcquire();
        double before = l.limit();

        finish(l, 40, 50);

        assertThat(l.limit()).isGreaterThan(before);
        assertThat(l.limit()).isLessThan(before + 40); // additive: far less than one per call at this size
        assertThat(l.decreases()).isZero();
    }

    @Test
    void aLimitNobodyIsUsingDoesNotGrow() {
        AdaptiveLimiter l = limiter(50, 1, 500);

        finish(l, 200, 50); // one call at a time against a limit of 50: the limit is not the bottleneck

        assertThat(l.limit()).isEqualTo(50.0);
    }

    @Test
    void theLimitNeverPassesTheMaximum() {
        AdaptiveLimiter l = limiter(5, 1, 6);
        l.tryAcquire();
        l.tryAcquire();
        l.tryAcquire();

        finish(l, 500, 20);

        assertThat(l.limit()).isEqualTo(6.0);
    }

    @Test
    void aSlowCallLowersTheLimitByTheBackoffFactor() {
        AdaptiveLimiter l = limiter(20, 2, 100);
        finish(l, 5, 50);              // baseline: 50 ms
        assertThat(l.baselineMs()).isEqualTo(50.0);
        l.tryAcquire();
        clock.addAndGet(500);

        l.onSuccess(200);              // 200 ms is 4x the baseline: queueing

        assertThat(l.limit()).isEqualTo(18.0);
        assertThat(l.decreases()).isEqualTo(1);
    }

    @Test
    void aBurstOfSlowCallsLowersItOnlyOncePerBaselineInterval() {
        AdaptiveLimiter l = limiter(20, 2, 100);
        finish(l, 5, 50);
        for (int i = 0; i < 10; i++) {
            l.tryAcquire();
        }
        clock.addAndGet(500);

        for (int i = 0; i < 10; i++) {
            l.onSuccess(300);          // ten slow replies at the same moment
        }

        assertThat(l.limit()).isEqualTo(18.0);

        clock.addAndGet(60);           // a baseline's worth of time later
        l.tryAcquire();
        l.onSuccess(300);
        assertThat(l.limit()).isEqualTo(16.2);
    }

    @Test
    void theLimitNeverDropsBelowTheMinimum() {
        AdaptiveLimiter l = limiter(5, 3, 100);
        finish(l, 3, 10);

        for (int i = 0; i < 50; i++) {
            l.tryAcquire();
            clock.addAndGet(100);
            l.onSuccess(500);
        }

        assertThat(l.limit()).isEqualTo(3.0);
        assertThat(l.tryAcquire()).isTrue();
    }

    @Test
    void aTimeoutCountsAsOverload() {
        AdaptiveLimiter l = limiter(20, 2, 100);
        finish(l, 3, 40);
        l.tryAcquire();
        clock.addAndGet(1000);

        l.onOverload();

        assertThat(l.limit()).isEqualTo(18.0);
        assertThat(l.inFlight()).isZero();
    }

    @Test
    void aTimeoutBeforeAnyMeasurementStillLowersTheLimit() {
        AdaptiveLimiter l = limiter(20, 2, 100);
        l.tryAcquire();

        l.onOverload();

        assertThat(l.limit()).isEqualTo(18.0);
        assertThat(l.baselineMs()).isEqualTo(-1.0);
    }

    @Test
    void theBaselineForgetsOldFastnessAfterTwoWindows() {
        AdaptiveLimiter l = limiter(100, 2, 100);
        finish(l, 3, 20);
        assertThat(l.baselineMs()).isEqualTo(20.0);

        clock.addAndGet(11_000);       // one window later the old low is still remembered
        finish(l, 1, 80);
        assertThat(l.baselineMs()).isEqualTo(20.0);

        clock.addAndGet(11_000);       // two windows later it is gone: 80 ms is the new normal
        finish(l, 1, 80);
        assertThat(l.baselineMs()).isEqualTo(80.0);
    }

    @Test
    void aCallJustAboveTheToleranceIsNotOverload() {
        AdaptiveLimiter l = limiter(10, 2, 100);
        finish(l, 3, 100);
        l.tryAcquire();
        clock.addAndGet(500);

        l.onSuccess(140);              // 1.4x the baseline, under the 1.5x tolerance

        assertThat(l.decreases()).isZero();
    }

    @Test
    void theConfigRejectsNonsense() {
        assertThatThrownBy(() -> new AdaptiveLimiter.Config(10, 0, 5, 1.5, 0.9, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveLimiter.Config(10, 5, 2, 1.5, 0.9, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveLimiter.Config(10, 1, 5, 1.0, 0.9, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveLimiter.Config(10, 1, 5, 1.5, 1.0, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveLimiter.Config(10, 1, 5, 1.5, 0.9, 0))
                .isInstanceOf(IllegalArgumentException.class);
        // the initial limit is pulled inside min..max rather than refused
        assertThat(new AdaptiveLimiter.Config(1000, 1, 5, 1.5, 0.9, 1000).initial()).isEqualTo(5.0);
    }

    @Test
    void manyThreadsNeverGetMoreSlotsThanTheLimit() throws Exception {
        AdaptiveLimiter l = new AdaptiveLimiter(new AdaptiveLimiter.Config(8, 8, 8, 1.5, 0.9, 10_000));
        java.util.concurrent.atomic.AtomicInteger granted = new java.util.concurrent.atomic.AtomicInteger();
        Thread[] threads = new Thread[32];
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                if (l.tryAcquire()) {
                    granted.incrementAndGet();
                }
            });
            threads[i].start();
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }

        assertThat(granted.get()).isEqualTo(8);
        assertThat(l.inFlight()).isEqualTo(8);
        assertThat(l.rejected()).isEqualTo(24);
    }
}
