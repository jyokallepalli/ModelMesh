package com.jyoka.modelmesh.tracing;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One timed step of a request: the whole request, the routing decision, one call to one provider.
 * A span that is not being recorded (tracing off, or the trace was not sampled) ignores everything
 * done to it, so code can call {@link #attr} without checking.
 */
public final class Span {

    public enum Kind {
        INTERNAL(1), SERVER(2), CLIENT(3);

        final int otlp;

        Kind(int otlp) {
            this.otlp = otlp;
        }
    }

    /** Stands in when there is no current span. Records nothing. */
    static final Span NONE = new Span(null, "0".repeat(32), "0".repeat(16), null, "none", Kind.INTERNAL, false);

    private final Tracer tracer;
    private final String traceId;
    private final String spanId;
    private final String parentSpanId;
    private final String name;
    private final Kind kind;
    private final boolean recording;
    private final long startEpochNanos;
    private final long startNanoTime;
    private final Map<String, Object> attributes = new LinkedHashMap<>();
    private final AtomicBoolean ended = new AtomicBoolean();
    private volatile long endEpochNanos;
    private volatile String errorMessage;

    Span(Tracer tracer, String traceId, String spanId, String parentSpanId, String name, Kind kind,
         boolean recording) {
        this.tracer = tracer;
        this.traceId = traceId;
        this.spanId = spanId;
        this.parentSpanId = parentSpanId;
        this.name = name;
        this.kind = kind;
        this.recording = recording;
        this.startEpochNanos = recording ? System.currentTimeMillis() * 1_000_000L : 0;
        this.startNanoTime = System.nanoTime();
    }

    /** Adds a key and value. Strings, whole numbers, decimals and booleans are kept as such; anything else as text. */
    public Span attr(String key, Object value) {
        if (recording && key != null && value != null && !ended.get()) {
            Object kept = value instanceof Integer i ? Long.valueOf(i)
                    : value instanceof Float f ? Double.valueOf(f)
                    : value instanceof String || value instanceof Long || value instanceof Double
                            || value instanceof Boolean ? value : value.toString();
            synchronized (attributes) {
                attributes.put(key, kept);
            }
        }
        return this;
    }

    /** Marks the span as failed. The message is cut to 200 characters. */
    public Span error(String message) {
        if (recording && !ended.get()) {
            String m = message == null ? "error" : message;
            errorMessage = m.length() > 200 ? m.substring(0, 200) : m;
        }
        return this;
    }

    /** Finishes the span and hands it to the exporter. Calling it again does nothing. */
    public void end() {
        if (recording && ended.compareAndSet(false, true)) {
            endEpochNanos = startEpochNanos + (System.nanoTime() - startNanoTime);
            tracer.finished(this);
        }
    }

    public TraceContext context() {
        return new TraceContext(traceId, spanId, recording);
    }

    public String traceId() {
        return traceId;
    }

    public String spanId() {
        return spanId;
    }

    public String parentSpanId() {
        return parentSpanId;
    }

    public String name() {
        return name;
    }

    public Kind kind() {
        return kind;
    }

    public boolean recording() {
        return recording;
    }

    public long startEpochNanos() {
        return startEpochNanos;
    }

    public long endEpochNanos() {
        return endEpochNanos;
    }

    public String errorMessage() {
        return errorMessage;
    }

    public Map<String, Object> attributes() {
        synchronized (attributes) {
            return new LinkedHashMap<>(attributes);
        }
    }
}
