package com.jyoka.modelmesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TraceContextTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    @Test
    void parsesAValidHeaderAndWritesItBack() {
        TraceContext c = TraceContext.parse("00-" + TRACE + "-" + SPAN + "-01");

        assertThat(c.traceId()).isEqualTo(TRACE);
        assertThat(c.spanId()).isEqualTo(SPAN);
        assertThat(c.sampled()).isTrue();
        assertThat(c.header()).isEqualTo("00-" + TRACE + "-" + SPAN + "-01");
    }

    @Test
    void theSampledFlagIsBitZero() {
        assertThat(TraceContext.parse("00-" + TRACE + "-" + SPAN + "-00").sampled()).isFalse();
        assertThat(TraceContext.parse("00-" + TRACE + "-" + SPAN + "-03").sampled()).isTrue();
        assertThat(TraceContext.parse("00-" + TRACE + "-" + SPAN + "-02").sampled()).isFalse();
    }

    @Test
    void upperCaseIsAcceptedAndNormalised() {
        TraceContext c = TraceContext.parse("00-" + TRACE.toUpperCase() + "-" + SPAN.toUpperCase() + "-01");

        assertThat(c.traceId()).isEqualTo(TRACE);
    }

    @Test
    void anythingMalformedIsIgnoredNotAnError() {
        String[] bad = {
            null, "", "garbage", "00-" + TRACE + "-" + SPAN,
            "00-" + TRACE.substring(1) + "-" + SPAN + "-01",
            "00-" + TRACE + "-" + SPAN.substring(1) + "-01",
            "00-" + "0".repeat(32) + "-" + SPAN + "-01",
            "00-" + TRACE + "-" + "0".repeat(16) + "-01",
            "ff-" + TRACE + "-" + SPAN + "-01",
            "00-" + TRACE + "-" + SPAN + "-1",
            "00-" + "g".repeat(32) + "-" + SPAN + "-01",
            "00-" + TRACE + "-" + SPAN + "-01-extra",
        };
        for (String h : bad) {
            assertThat(TraceContext.parse(h)).as("header %s", h).isNull();
        }
    }

    @Test
    void aNewerVersionMayAddFields() {
        assertThat(TraceContext.parse("01-" + TRACE + "-" + SPAN + "-01-more")).isNotNull();
    }
}
