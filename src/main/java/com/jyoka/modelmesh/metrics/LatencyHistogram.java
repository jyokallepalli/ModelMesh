package com.jyoka.modelmesh.metrics;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lock-free latency histogram for percentiles.
 *
 * Buckets: one per millisecond from 0 to 1000 ms, one per 10 ms from 1010 to 10000 ms,
 * and one overflow bucket above that. A percentile is the upper edge of the bucket that
 * holds the requested rank (never above the largest value seen), so it is accurate to
 * 1 ms up to one second and to 10 ms up to ten seconds. Recording is a few atomic adds,
 * so it is safe to call from many request threads.
 */
public class LatencyHistogram {
    private static final int FINE_LIMIT_MS = 1000;
    private static final int COARSE_LIMIT_MS = 10_000;
    private static final int COARSE_STEP_MS = 10;
    private static final int FINE_BUCKETS = FINE_LIMIT_MS + 1;                      // 0..1000
    private static final int COARSE_BUCKETS = (COARSE_LIMIT_MS - FINE_LIMIT_MS) / COARSE_STEP_MS;
    private static final int OVERFLOW = FINE_BUCKETS + COARSE_BUCKETS;

    private final LongAdder[] buckets = new LongAdder[OVERFLOW + 1];
    private final LongAdder count = new LongAdder();
    private final LongAdder sumMs = new LongAdder();
    private final AtomicLong maxMs = new AtomicLong();

    public LatencyHistogram() {
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = new LongAdder();
        }
    }

    public void record(long ms) {
        long value = Math.max(0, ms);
        buckets[indexOf(value)].increment();
        count.increment();
        sumMs.add(value);
        maxMs.accumulateAndGet(value, Math::max);
    }

    public long count() {
        return count.sum();
    }

    public long sumMs() {
        return sumMs.sum();
    }

    public long maxMs() {
        return maxMs.get();
    }

    /** Smallest latency (in ms) that at least fraction p of recorded values are at or below. */
    public long percentile(double p) {
        long total = count.sum();
        if (total == 0) {
            return 0;
        }
        long rank = Math.max(1, (long) Math.ceil(p * total));
        long seen = 0;
        for (int i = 0; i < buckets.length; i++) {
            seen += buckets[i].sum();
            if (seen >= rank) {
                return Math.min(upperBoundMs(i), maxMs.get());
            }
        }
        return maxMs.get();
    }

    /**
     * Number of recorded values at or below boundMs. boundMs should sit on a bucket edge
     * (any whole ms up to 1000, or a multiple of 10 up to 10000).
     */
    public long countAtMost(long boundMs) {
        int last = indexOf(Math.max(0, boundMs));
        long total = 0;
        for (int i = 0; i <= last; i++) {
            total += buckets[i].sum();
        }
        return total;
    }

    public LatencySummary summary() {
        long n = count.sum();
        double mean = n == 0 ? 0.0 : (double) sumMs.sum() / n;
        return new LatencySummary(n, Math.round(mean * 100) / 100.0,
                percentile(0.50), percentile(0.95), percentile(0.99), maxMs.get());
    }

    public void reset() {
        for (LongAdder bucket : buckets) {
            bucket.reset();
        }
        count.reset();
        sumMs.reset();
        maxMs.set(0);
    }

    static int indexOf(long ms) {
        if (ms <= FINE_LIMIT_MS) {
            return (int) ms;
        }
        if (ms > COARSE_LIMIT_MS) {
            return OVERFLOW;
        }
        return FINE_LIMIT_MS + (int) ((ms - FINE_LIMIT_MS + COARSE_STEP_MS - 1) / COARSE_STEP_MS);
    }

    private long upperBoundMs(int index) {
        if (index <= FINE_LIMIT_MS) {
            return index;
        }
        if (index < OVERFLOW) {
            return FINE_LIMIT_MS + (long) COARSE_STEP_MS * (index - FINE_LIMIT_MS);
        }
        return maxMs.get();
    }
}
