package com.jyoka.modelmesh.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TokenBucketTest {

    private final AtomicLong nowNanos = new AtomicLong();

    private void advanceMs(long ms) {
        nowNanos.addAndGet(ms * 1_000_000L);
    }

    @Test
    void allowsABurstUpToCapacityThenRejects() {
        TokenBucket bucket = new TokenBucket(3, 1, nowNanos::get);

        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isFalse();
    }

    @Test
    void refillsOverTime() {
        TokenBucket bucket = new TokenBucket(2, 2, nowNanos::get); // 2 tokens per second
        bucket.tryAcquire();
        bucket.tryAcquire();
        assertThat(bucket.tryAcquire()).isFalse();

        advanceMs(500); // one token

        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isFalse();
    }

    @Test
    void neverHoldsMoreThanCapacity() {
        TokenBucket bucket = new TokenBucket(2, 10, nowNanos::get);

        advanceMs(60_000); // idle for a minute

        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isFalse();
    }

    @Test
    void retryAfterIsTheTimeUntilTheNextToken() {
        TokenBucket bucket = new TokenBucket(1, 2, nowNanos::get); // one token per 500 ms
        bucket.tryAcquire();

        assertThat(bucket.retryAfterMs()).isEqualTo(500);

        advanceMs(200);

        assertThat(bucket.retryAfterMs()).isEqualTo(300);
    }

    @Test
    void retryAfterIsZeroWhenATokenIsAvailable() {
        TokenBucket bucket = new TokenBucket(1, 1, nowNanos::get);

        assertThat(bucket.retryAfterMs()).isZero();
    }
}
