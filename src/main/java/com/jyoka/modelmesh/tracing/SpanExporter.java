package com.jyoka.modelmesh.tracing;

/** Where finished spans go. {@link #export} must never block or throw: tracing may not slow a request down. */
public interface SpanExporter extends AutoCloseable {
    void export(Span span);

    @Override
    default void close() {
    }
}
