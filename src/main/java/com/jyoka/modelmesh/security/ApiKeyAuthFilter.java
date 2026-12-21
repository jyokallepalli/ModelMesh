package com.jyoka.modelmesh.security;

import com.jyoka.modelmesh.metrics.Metrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Runs before every request. When authentication is off it does nothing.
 * When it is on, {@link AuthPolicy} decides: an allowed request carries its
 * {@link Caller} on to the controllers as a request attribute, and a refused
 * one is answered here with a JSON error, before any controller runs.
 */
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private final boolean enabled;
    private final AuthPolicy policy;
    private final Metrics metrics;

    public ApiKeyAuthFilter(boolean enabled, AuthPolicy policy, Metrics metrics) {
        this.enabled = enabled;
        this.policy = policy;
        this.metrics = metrics;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!enabled) {
            chain.doFilter(request, response);
            return;
        }
        String authorization = request.getHeader("Authorization");
        String apiKey = request.getHeader("X-API-Key");
        AuthPolicy.Decision decision = policy.decide(request.getRequestURI(), authorization, apiKey);

        switch (decision.verdict()) {
            case ALLOW -> {
                if (decision.caller() != null) {
                    request.setAttribute(Caller.ATTRIBUTE, decision.caller());
                }
                chain.doFilter(request, response);
            }
            case BAD_REQUEST -> {
                metrics.authRejected("bad_path");
                reject(response, 400, "bad_request", "The request path is not valid.", false);
            }
            case UNAUTHORIZED -> {
                boolean missing = AuthPolicy.keyMissing(authorization, apiKey);
                metrics.authRejected(missing ? "missing_key" : "invalid_key");
                reject(response, 401, "unauthorized",
                        missing ? "An API key is required. Send it as 'Authorization: Bearer KEY' or 'X-API-Key: KEY'."
                                : "The API key is not valid.", true);
            }
            case FORBIDDEN -> {
                metrics.authRejected("forbidden");
                reject(response, 403, "forbidden", "This endpoint needs an admin key.", false);
            }
        }
    }

    /** The messages are fixed text: nothing from the request is echoed back. */
    private static void reject(HttpServletResponse response, int status, String code, String message,
                               boolean challenge) throws IOException {
        response.setStatus(status);
        if (challenge) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"error\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
