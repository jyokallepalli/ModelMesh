package com.jyoka.modelmesh.tracing;

import java.security.SecureRandom;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * Makes spans, remembers which one is current on each thread, and passes finished ones to an exporter.
 * With no exporter ({@link #noop()}) nothing is recorded and the cost is one thread-local read per call,
 * but ids are still made so every request has a request id.
 */
public final class Tracer implements AutoCloseable {

    private static final ThreadLocal<Span> CURRENT = new ThreadLocal<>();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SpanExporter exporter;
    private final double sampleRate;

    private Tracer(SpanExporter exporter, double sampleRate) {
        this.exporter = exporter;
        this.sampleRate = Math.max(0.0, Math.min(1.0, sampleRate));
    }

    public static Tracer noop() {
        return new Tracer(null, 0);
    }

    /** sampleRate: the share of new traces (those not started by a caller's traceparent) that are recorded. */
    public static Tracer recording(SpanExporter exporter, double sampleRate) {
        if (exporter == null) {
            throw new IllegalArgumentException("exporter is required");
        }
        return new Tracer(exporter, sampleRate);
    }

    public boolean enabled() {
        return exporter != null;
    }

    /**
     * The span for a request that has just arrived. If the caller sent a valid traceparent, this joins its
     * trace and follows its sampling decision; otherwise it starts a new trace.
     */
    public Span startServer(String name, TraceContext remote) {
        String traceId = remote != null ? remote.traceId() : randomHex(16);
        String parent = remote != null ? remote.spanId() : null;
        boolean record = enabled() && (remote != null ? remote.sampled() : RANDOM.nextDouble() < sampleRate);
        return new Span(this, traceId, randomHex(8), parent, name, Span.Kind.SERVER, record);
    }

    /** A step inside the current span. Outside any recorded span this is a span that records nothing. */
    public Span startChild(String name, Span.Kind kind) {
        Span parent = CURRENT.get();
        if (parent == null || !parent.recording()) {
            return Span.NONE;
        }
        return new Span(this, parent.traceId(), randomHex(8), parent.spanId(), name, kind, true);
    }

    /** The current span of this thread, or a span that records nothing. */
    public static Span current() {
        Span s = CURRENT.get();
        return s == null ? Span.NONE : s;
    }

    /** Makes {@code span} the current one until the scope is closed. Use in try-with-resources. */
    public Scope open(Span span) {
        Span previous = CURRENT.get();
        CURRENT.set(span);
        return new Scope(previous);
    }

    /** Wraps work that will run on another thread so it sees the span that is current now. */
    public <T> Supplier<T> propagate(Supplier<T> task) {
        Span captured = CURRENT.get();
        return () -> {
            try (Scope ignored = new Scope(swap(captured))) {
                return task.get();
            }
        };
    }

    public <T> Callable<T> propagateCall(Callable<T> task) {
        Span captured = CURRENT.get();
        return () -> {
            try (Scope ignored = new Scope(swap(captured))) {
                return task.call();
            }
        };
    }

    private static Span swap(Span next) {
        Span previous = CURRENT.get();
        if (next == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(next);
        }
        return previous;
    }

    void finished(Span span) {
        try {
            exporter.export(span);
        } catch (RuntimeException e) {
            // tracing must never break a request
        }
    }

    @Override
    public void close() {
        if (exporter != null) {
            exporter.close();
        }
    }

    static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        boolean zero;
        do {
            RANDOM.nextBytes(b);
            zero = true;
            for (byte x : b) {
                zero &= x == 0;
            }
        } while (zero); // an all-zero id is invalid in W3C Trace Context
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    /** Restores the previous current span on close. */
    public static final class Scope implements AutoCloseable {
        private final Span previous;

        Scope(Span previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
