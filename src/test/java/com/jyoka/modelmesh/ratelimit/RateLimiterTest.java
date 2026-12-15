package com.jyoka.modelmesh.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    private final AtomicLong nowNanos = new AtomicLong();

    @Test
    void limitsEachClientSeparately() {
        RateLimiter limiter = new RateLimiter(2, 1, nowNanos::get);

        limiter.check("alice");
        limiter.check("alice");

        assertThatThrownBy(() -> limiter.check("alice"))
                .isInstanceOf(RateLimitExceededException.class);
        assertThatCode(() -> limiter.check("bob")).doesNotThrowAnyException();
    }

    @Test
    void requestsWithoutAClientIdShareOneBucket() {
        RateLimiter limiter = new RateLimiter(2, 1, nowNanos::get);

        limiter.check(null);
        limiter.check("");

        assertThatThrownBy(() -> limiter.check("  "))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void tellsTheClientHowLongToWait() {
        RateLimiter limiter = new RateLimiter(1, 2, nowNanos::get); // one token per 500 ms
        limiter.check("alice");

        assertThatThrownBy(() -> limiter.check("alice"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        e -> assertThat(e.retryAfterMs()).isEqualTo(500));
    }

    @Test
    void allowsRequestsAgainAfterTheRefill() {
        RateLimiter limiter = new RateLimiter(1, 1, nowNanos::get);
        limiter.check("alice");
        assertThatThrownBy(() -> limiter.check("alice"))
                .isInstanceOf(RateLimitExceededException.class);

        nowNanos.addAndGet(1_000_000_000L);

        assertThatCode(() -> limiter.check("alice")).doesNotThrowAnyException();
    }
}
