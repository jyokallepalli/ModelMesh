package com.jyoka.modelmesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TracerTest {

    private final RecordingExporter exporter = new RecordingExporter();

    @Test
    void aNoopTracerRecordsNothingButStillMakesIds() {
        Tracer tracer = Tracer.noop();

        Span request = tracer.startServer("GET /x", null);
        request.attr("a", "b").end();

        assertThat(tracer.enabled()).isFalse();
        assertThat(request.recording()).isFalse();
        assertThat(request.traceId()).hasSize(32).matches("[0-9a-f]{32}");
        assertThat(request.spanId()).hasSize(16);
        assertThat(request.attributes()).isEmpty();
    }

    @Test
    void childSpansJoinTheirParentsTraceAndPointAtIt() {
        Tracer tracer = Tracer.recording(exporter, 1.0);
        Span root = tracer.startServer("root", null);
        try (Tracer.Scope ignored = tracer.open(root)) {
            Span child = tracer.startChild("child", Span.Kind.INTERNAL);
            try (Tracer.Scope inner = tracer.open(child)) {
                Span grandchild = tracer.startChild("grandchild", Span.Kind.CLIENT);
                grandchild.end();
            }
            child.end();
        }
        root.end();

        Span child = exporter.only("child");
        Span grandchild = exporter.only("grandchild");
        assertThat(child.traceId()).isEqualTo(root.traceId());
        assertThat(child.parentSpanId()).isEqualTo(root.spanId());
        assertThat(grandchild.parentSpanId()).isEqualTo(child.spanId());
        assertThat(root.parentSpanId()).isNull();
        assertThat(exporter.spans()).hasSize(3);
    }

    @Test
    void theScopeRestoresWhatWasCurrentBefore() {
        Tracer tracer = Tracer.recording(exporter, 1.0);
        Span a = tracer.startServer("a", null);
        Span b = tracer.startServer("b", null);

        try (Tracer.Scope s1 = tracer.open(a)) {
            try (Tracer.Scope s2 = tracer.open(b)) {
                assertThat(Tracer.current()).isSameAs(b);
            }
            assertThat(Tracer.current()).isSameAs(a);
        }

        assertThat(Tracer.current().recording()).isFalse();
    }

    @Test
    void aChildOutsideAnyRecordedSpanIsNotRecorded() {
        Tracer tracer = Tracer.recording(exporter, 1.0);

        Span orphan = tracer.startChild("orphan", Span.Kind.INTERNAL);
        orphan.attr("k", "v").end();

        assertThat(orphan.recording()).isFalse();
        assertThat(exporter.spans()).isEmpty();
    }

    @Test
    void workHandedToAnotherThreadStillSeesTheCurrentSpan() throws Exception {
        Tracer tracer = Tracer.recording(exporter, 1.0);
        Span root = tracer.startServer("root", null);
        AtomicReference<Span> seen = new AtomicReference<>();
        AtomicReference<Span> after = new AtomicReference<>();
        AtomicReference<Span> callableSaw = new AtomicReference<>();
        try (Tracer.Scope ignored = tracer.open(root)) {
            // wrapped on the owning thread, as the gateway does, then run elsewhere
            java.util.function.Supplier<String> wrapped = tracer.propagate(() -> {
                seen.set(Tracer.current());
                return "x";
            });
            java.util.concurrent.Callable<String> wrappedCall = tracer.propagateCall(() -> {
                callableSaw.set(Tracer.current());
                return "y";
            });
            Thread t = new Thread(() -> {
                wrapped.get();
                try {
                    wrappedCall.call();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                after.set(Tracer.current());
            });
            t.start();
            t.join();
        }

        assertThat(seen.get()).isSameAs(root);
        assertThat(callableSaw.get()).isSameAs(root);
        assertThat(after.get().recording()).as("the other thread is left clean afterwards").isFalse();
    }

    @Test
    void anIncomingTraceparentIsJoinedAndItsSamplingFollowed() {
        Tracer tracer = Tracer.recording(exporter, 0.0); // would sample nothing on its own
        TraceContext sampled = TraceContext.parse("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        TraceContext notSampled = TraceContext.parse("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00");

        Span joined = tracer.startServer("a", sampled);
        Span skipped = tracer.startServer("b", notSampled);

        assertThat(joined.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(joined.parentSpanId()).isEqualTo("00f067aa0ba902b7");
        assertThat(joined.recording()).isTrue();
        assertThat(skipped.recording()).isFalse();
        assertThat(skipped.traceId()).isEqualTo(joined.traceId());
    }

    @Test
    void theSampleRateAppliesToNewTracesOnly() {
        Tracer none = Tracer.recording(exporter, 0.0);
        Tracer all = Tracer.recording(exporter, 1.0);
        Tracer some = Tracer.recording(exporter, 0.5);

        assertThat(none.startServer("x", null).recording()).isFalse();
        assertThat(all.startServer("x", null).recording()).isTrue();
        int recorded = 0;
        for (int i = 0; i < 1000; i++) {
            if (some.startServer("x", null).recording()) {
                recorded++;
            }
        }
        assertThat(recorded).isBetween(400, 600);
    }

    @Test
    void attributesKeepTheirKindAndALateOneIsIgnored() {
        Tracer tracer = Tracer.recording(exporter, 1.0);
        Span s = tracer.startServer("s", null);

        s.attr("text", "x").attr("int", 5).attr("long", 6L).attr("double", 1.5).attr("bool", true)
                .attr("other", new StringBuilder("sb")).attr("nothing", null);
        s.end();
        s.attr("late", "no");

        var attrs = s.attributes();
        assertThat(attrs.get("text")).isEqualTo("x");
        assertThat(attrs.get("int")).isEqualTo(5L);
        assertThat(attrs.get("long")).isEqualTo(6L);
        assertThat(attrs.get("double")).isEqualTo(1.5);
        assertThat(attrs.get("bool")).isEqualTo(true);
        assertThat(attrs.get("other")).isEqualTo("sb");
        assertThat(attrs.containsKey("nothing")).isFalse();
        assertThat(attrs.containsKey("late")).isFalse();
    }

    @Test
    void aSpanEndsOnceAndTheEndComesAfterTheStart() throws Exception {
        Tracer tracer = Tracer.recording(exporter, 1.0);
        Span s = tracer.startServer("s", null);
        Thread.sleep(15);

        s.end();
        s.end();

        assertThat(exporter.spans()).hasSize(1);
        assertThat(s.endEpochNanos() - s.startEpochNanos()).isGreaterThanOrEqualTo(10_000_000L);
    }

    @Test
    void errorsAreKeptAndLongMessagesCut() {
        Tracer tracer = Tracer.recording(exporter, 1.0);
        Span s = tracer.startServer("s", null);

        s.error("x".repeat(500));

        assertThat(s.errorMessage()).hasSize(200);
        assertThat(tracer.startServer("t", null).errorMessage()).isNull();
    }

    @Test
    void aBrokenExporterNeverBreaksTheRequest() {
        Tracer tracer = Tracer.recording(span -> {
            throw new IllegalStateException("collector exploded");
        }, 1.0);
        Span s = tracer.startServer("s", null);

        s.end(); // must not throw

        assertThat(s.recording()).isTrue();
    }

    @Test
    void generatedIdsAreValidAndDifferent() {
        Tracer tracer = Tracer.noop();
        String a = tracer.startServer("a", null).traceId();
        String b = tracer.startServer("b", null).traceId();

        assertThat(a).isNotEqualTo(b);
        assertThat(a).isNotEqualTo("0".repeat(32));
    }
}
