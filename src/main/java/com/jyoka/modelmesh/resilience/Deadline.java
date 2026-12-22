package com.jyoka.modelmesh.resilience;

import com.jyoka.modelmesh.provider.DeadlineExceededException;

/** A point in time by which the whole request must be finished. {@link #NONE} never expires. */
public final class Deadline {
    public static final Deadline NONE = new Deadline(0, Long.MAX_VALUE);

    private final long totalMs;
    private final long endNanos;

    private Deadline(long totalMs, long endNanos) {
        this.totalMs = totalMs;
        this.endNanos = endNanos;
    }

    public static Deadline after(long ms) {
        long nanos = System.nanoTime() + ms * 1_000_000L;
        return new Deadline(ms, nanos);
    }

    public boolean isNone() {
        return endNanos == Long.MAX_VALUE;
    }

    public long totalMs() {
        return totalMs;
    }

    /** Milliseconds left (never negative); Long.MAX_VALUE when there is no deadline. */
    public long remainingMs() {
        if (isNone()) {
            return Long.MAX_VALUE;
        }
        long left = endNanos - System.nanoTime();
        return left <= 0 ? 0 : Math.max(1, left / 1_000_000L);
    }

    public boolean expired() {
        return !isNone() && System.nanoTime() >= endNanos;
    }

    /** Throws when the time is up. */
    public void check(String where) {
        if (expired()) {
            throw exceeded(where);
        }
    }

    public DeadlineExceededException exceeded(String where) {
        return new DeadlineExceededException("request deadline of " + totalMs + " ms exceeded"
                + (where == null ? "" : " (" + where + ")"));
    }
}
