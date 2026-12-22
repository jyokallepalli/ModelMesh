package com.jyoka.modelmesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestIdFilterTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    private final RecordingExporter exporter = new RecordingExporter();
    private final Tracer tracer = Tracer.recording(exporter, 1.0);
    private final RequestIdFilter filter = new RequestIdFilter(tracer);

    private static MockHttpServletRequest post(String path) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", path);
        r.setRequestURI(path);
        return r;
    }

    @Test
    void aRequestWithoutAnIdGetsTheTraceIdAsItsRequestId() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(post("/v1/chat"), response, new MockFilterChain());

        Span span = exporter.only("POST /v1/chat");
        assertThat(response.getHeader("X-Request-Id")).isEqualTo(span.traceId()).hasSize(32);
        assertThat(span.attributes().get("mesh.request_id")).isEqualTo(span.traceId());
    }

    @Test
    void aSensibleCallerIdIsKeptAndEchoed() throws Exception {
        MockHttpServletRequest request = post("/v1/chat");
        request.addHeader("X-Request-Id", "order-1234:retry.2_a");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getHeader("X-Request-Id")).isEqualTo("order-1234:retry.2_a");
        assertThat(exporter.only("POST").attributes().get("mesh.request_id")).isEqualTo("order-1234:retry.2_a");
    }

    @Test
    void anUnsafeOrOverlongCallerIdIsReplacedNotEchoed() throws Exception {
        String[] bad = {"has space", "new\r\nline: x", "semi;colon", "x".repeat(65), "", "caf\u00e9"};
        for (String id : bad) {
            MockHttpServletRequest request = post("/v1/chat");
            request.addHeader("X-Request-Id", id);
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter.doFilter(request, response, new MockFilterChain());

            assertThat(response.getHeader("X-Request-Id")).as("for %s", id).matches("[0-9a-f]{32}");
        }
    }

    @Test
    void aValidTraceparentIsJoined() throws Exception {
        MockHttpServletRequest request = post("/v1/chat");
        request.addHeader("traceparent", "00-" + TRACE + "-" + SPAN + "-01");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        Span span = exporter.only("POST");
        assertThat(span.traceId()).isEqualTo(TRACE);
        assertThat(span.parentSpanId()).isEqualTo(SPAN);
        assertThat(response.getHeader("X-Request-Id")).isEqualTo(TRACE);
    }

    @Test
    void aBrokenTraceparentIsIgnored() throws Exception {
        MockHttpServletRequest request = post("/v1/chat");
        request.addHeader("traceparent", "not-a-header");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(exporter.only("POST").parentSpanId()).isNull();
        assertThat(response.getHeader("X-Request-Id")).matches("[0-9a-f]{32}");
    }

    @Test
    void theIdIsInTheLogContextWhileTheRequestRunsAndGoneAfterwards() throws Exception {
        AtomicReference<String> duringRequest = new AtomicReference<>();
        AtomicReference<String> duringTrace = new AtomicReference<>();
        AtomicReference<Span> current = new AtomicReference<>();
        MockHttpServletRequest request = post("/v1/chat");
        request.addHeader("X-Request-Id", "abc-1");
        FilterChain chain = (req, res) -> {
            duringRequest.set(MDC.get("requestId"));
            duringTrace.set(MDC.get("traceId"));
            current.set(Tracer.current());
        };

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(duringRequest.get()).isEqualTo("abc-1");
        assertThat(duringTrace.get()).isEqualTo(exporter.only("POST").traceId());
        assertThat(current.get()).as("the request span is current inside the chain").isNotNull();
        assertThat(current.get().traceId()).isEqualTo(exporter.only("POST").traceId());
        assertThat(MDC.get("requestId")).isNull();
        assertThat(MDC.get("traceId")).isNull();
        assertThat(Tracer.current().recording()).isFalse();
    }

    @Test
    void theSpanRecordsMethodPathAndStatus() throws Exception {
        FilterChain chain = (req, res) -> ((HttpServletResponse) res).setStatus(429);

        filter.doFilter(post("/v1/chat"), new MockHttpServletResponse(), chain);

        Span span = exporter.only("POST");
        assertThat(span.attributes().get("http.request.method")).isEqualTo("POST");
        assertThat(span.attributes().get("url.path")).isEqualTo("/v1/chat");
        assertThat(span.attributes().get("http.response.status_code")).isEqualTo(429L);
        assertThat(span.errorMessage()).as("a 429 is the client's problem, not a server error").isNull();
    }

    @Test
    void aServerErrorMarksTheSpanFailed() throws Exception {
        FilterChain chain = (req, res) -> ((HttpServletResponse) res).setStatus(503);

        filter.doFilter(post("/v1/chat"), new MockHttpServletResponse(), chain);

        assertThat(exporter.only("POST").errorMessage()).isEqualTo("HTTP 503");
    }

    @Test
    void anExceptionFromTheChainMarksTheSpanFailedAndStillCleansUp() {
        FilterChain chain = (req, res) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> filter.doFilter(post("/v1/chat"), new MockHttpServletResponse(), chain))
                .isInstanceOf(IllegalStateException.class);

        assertThat(exporter.only("POST").errorMessage()).contains("boom");
        assertThat(MDC.get("requestId")).isNull();
        assertThat(Tracer.current().recording()).isFalse();
    }

    @Test
    void probesAndMetricsAreLeftOut() throws Exception {
        for (String path : new String[] {"/metrics", "/actuator/health", "/actuator/health/readiness"}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();

            filter.doFilter(post(path), response, chain);

            assertThat(response.getHeader("X-Request-Id")).as(path).isNull();
            assertThat(chain.getRequest()).as(path).isNotNull();
        }
        assertThat(exporter.spans()).isEmpty();
    }

    @Test
    void withTracingOffRequestsStillGetIdsButNothingIsRecorded() throws Exception {
        RequestIdFilter off = new RequestIdFilter(Tracer.noop());
        MockHttpServletResponse response = new MockHttpServletResponse();

        off.doFilter(post("/v1/chat"), response, new MockFilterChain());

        assertThat(response.getHeader("X-Request-Id")).matches("[0-9a-f]{32}");
        assertThat(exporter.spans()).isEmpty();
    }

    @Test
    void acceptableAllowsOnlyPlainCharacters() {
        assertThat(RequestIdFilter.acceptable("a-B_3.4:5")).isEqualTo("a-B_3.4:5");
        assertThat(RequestIdFilter.acceptable(null)).isNull();
        assertThat(RequestIdFilter.acceptable("a/b")).isNull();
        assertThat(RequestIdFilter.acceptable("x".repeat(64))).isNotNull();
    }
}
