package com.jyoka.modelmesh.resilience;

import java.util.function.LongSupplier;

/**
 * An adaptive concurrency limit for one provider: how many calls may be in flight at once is not a number
 * somebody guessed but something the gateway learns from how the provider is responding.
 *
 * It is additive-increase, multiplicative-decrease (like TCP congestion control), driven by latency:
 * <ul>
 *   <li>The baseline is the lowest latency seen in the last two windows: what a call costs when the
 *       provider is not overloaded.</li>
 *   <li>A call that takes more than baseline x tolerance means requests are queueing inside the provider.
 *       The limit is multiplied by backoff (but at most once per baseline-length, so a burst of slow
 *       replies cannot crash it to the minimum).</li>
 *   <li>A call that is fast and finished while the limit was actually in use raises the limit slowly
 *       (+1/limit per call, about +1 per limit's worth of calls). A limit nobody is using does not grow.</li>
 *   <li>A provider timeout counts as overload.</li>
 * </ul>
 * A call that would exceed the limit is refused at once ({@link #tryAcquire()} is false), so the caller can
 * fail over or answer 503 immediately instead of joining a queue that only makes everything slower.
 *
 * Latency is a noisy signal for language models (answer length varies a lot), so tune tolerance; and the
 * baseline learns from whatever it sees first, so a provider that is already overloaded when the gateway
 * starts looks normal until a faster reply is seen. Both limits are described in the README.
 */
public final class AdaptiveLimiter {

    /** initial/min/max limits, tolerance (latency ratio that counts as overload), backoff (0..1), window length. */
    public record Config(double initial, double min, double max, double tolerance, double backoff, long windowMs) {
        public Config {
            if (min < 1) {
                throw new IllegalArgumentException("min limit must be at least 1");
            }
            if (max < min) {
                throw new IllegalArgumentException("max limit must not be below the min limit");
            }
            if (tolerance <= 1.0) {
                throw new IllegalArgumentException("tolerance must be above 1");
            }
            if (backoff <= 0.0 || backoff >= 1.0) {
                throw new IllegalArgumentException("backoff must be between 0 and 1");
            }
            if (windowMs <= 0) {
                throw new IllegalArgumentException("window must be above zero");
            }
            initial = Math.max(min, Math.min(max, initial));
        }

        public static Config defaults() {
            return new Config(20, 2, 500, 1.5, 0.9, 10_000);
        }
    }

    /** Fixed 1 ms of slack so that jitter on very fast calls is not mistaken for overload. */
    private static final double SLACK_MS = 2.0;

    private final Config config;
    private final LongSupplier clockMs;
    private double limit;
    private int inFlight;
    private long rejected;
    private long decreases;
    private double currentMin = Double.MAX_VALUE;
    private double previousMin = Double.MAX_VALUE;
    private long windowStart = Long.MIN_VALUE;
    private long lastDecrease = Long.MIN_VALUE / 2;

    public AdaptiveLimiter(Config config) {
        this(config, System::currentTimeMillis);
    }

    public AdaptiveLimiter(Config config, LongSupplier clockMs) {
        this.config = config;
        this.clockMs = clockMs;
        this.limit = config.initial();
    }

    /** Takes a slot if there is one. False means the provider is at its limit: do not call it. */
    public synchronized boolean tryAcquire() {
        if (inFlight < (int) Math.floor(limit)) {
            inFlight++;
            return true;
        }
        rejected++;
        return false;
    }

    /** Gives a slot back without learning anything (a stream, a retried call, a request cut short). */
    public synchronized void release() {
        if (inFlight > 0) {
            inFlight--;
        }
    }

    /** A call finished normally in rttMs on its first attempt: give the slot back and learn from it. */
    public synchronized void onSuccess(long rttMs) {
        long now = clockMs.getAsLong();
        double rtt = Math.max(0, rttMs);
        if (windowStart == Long.MIN_VALUE) {
            windowStart = now;
        }
        if (now - windowStart >= config.windowMs()) {
            previousMin = currentMin;
            currentMin = Double.MAX_VALUE;
            windowStart = now;
        }
        currentMin = Math.min(currentMin, rtt);
        double baseline = Math.min(currentMin, previousMin);
        int inFlightBefore = inFlight;
        release();
        if (rtt > baseline * config.tolerance() + SLACK_MS) {
            decrease(now, baseline);
        } else if (inFlightBefore * 2 >= limit) {
            limit = Math.min(config.max(), limit + 1.0 / limit);
        }
    }

    /** The provider timed out: that is overload. Gives the slot back and lowers the limit. */
    public synchronized void onOverload() {
        long now = clockMs.getAsLong();
        double baseline = Math.min(currentMin, previousMin);
        release();
        decrease(now, baseline == Double.MAX_VALUE ? 0 : baseline);
    }

    private void decrease(long now, double baselineMs) {
        long gap = Math.max(20, (long) baselineMs);
        if (now - lastDecrease < gap) {
            return;
        }
        lastDecrease = now;
        double lowered = Math.max(config.min(), limit * config.backoff());
        if (lowered < limit) {
            decreases++;
        }
        limit = lowered;
    }

    public synchronized double limit() {
        return limit;
    }

    public synchronized int inFlight() {
        return inFlight;
    }

    public synchronized long rejected() {
        return rejected;
    }

    public synchronized long decreases() {
        return decreases;
    }

    /** The lowest latency seen recently in ms, or -1 if nothing has been measured yet. */
    public synchronized double baselineMs() {
        double b = Math.min(currentMin, previousMin);
        return b == Double.MAX_VALUE ? -1 : b;
    }
}
