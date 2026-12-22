package com.jyoka.modelmesh.tracing;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gives every request an id and a server span.
 *
 * The id is the caller's {@code X-Request-Id} if it is a sensible value, otherwise the trace id (32 hex
 * characters). It is sent back as {@code X-Request-Id}, and is in the log lines of the request (log key
 * {@code requestId}), so one id finds the request in the client, the load balancer, the logs and the trace.
 * If the caller sent a valid {@code traceparent} the request joins that trace.
 *
 * Runs before authentication so refused requests (401, 429) have ids and spans too. Health checks and
 * /metrics are left out: a probe every few seconds would bury the real traffic.
 */
public class RequestIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Request-Id";
    public static final String MDC_REQUEST_ID = "requestId";
    public static final String MDC_TRACE_ID = "traceId";

    private final Tracer tracer;

    public RequestIdFilter(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/metrics") || path.startsWith("/actuator");
    }

    /** The caller's id if it is 1 to 64 characters of letters, digits and . _ - : otherwise null. */
    static String acceptable(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) {
            return null;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = c < 128 && Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-' || c == ':';
            if (!ok) {
                return null;
            }
        }
        return id;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Span span = tracer.startServer(request.getMethod() + " " + request.getRequestURI(),
                TraceContext.parse(request.getHeader(TraceContext.HEADER)));
        String requestId = acceptable(request.getHeader(HEADER));
        if (requestId == null) {
            requestId = span.traceId();
        }
        response.setHeader(HEADER, requestId);
        span.attr("http.request.method", request.getMethod())
                .attr("url.path", request.getRequestURI())
                .attr("mesh.request_id", requestId);
        MDC.put(MDC_REQUEST_ID, requestId);
        MDC.put(MDC_TRACE_ID, span.traceId());
        try (Tracer.Scope ignored = tracer.open(span)) {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException e) {
            span.error(e.toString());
            throw e;
        } finally {
            int status = response.getStatus();
            span.attr("http.response.status_code", (long) status);
            if (status >= 500) {
                span.error("HTTP " + status);
            }
            span.end();
            MDC.remove(MDC_REQUEST_ID);
            MDC.remove(MDC_TRACE_ID);
        }
    }
}
