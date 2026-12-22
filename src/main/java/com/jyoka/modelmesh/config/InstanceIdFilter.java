package com.jyoka.modelmesh.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the name of this gateway instance on every response as {@code X-Served-By}. With several
 * instances behind a load balancer this is how a client (or the load generator) can see which one
 * answered, and how a failure test can show that traffic moved away from a stopped instance.
 * It runs before authentication, so refused requests carry the header too.
 */
public class InstanceIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Served-By";

    private final String instanceId;

    public InstanceIdFilter(String instanceId) {
        this.instanceId = resolve(instanceId, System.getenv("HOSTNAME"));
    }

    /** The configured id, else the host name (a pod name in Kubernetes), else "local". */
    static String resolve(String configured, String hostname) {
        if (configured != null && !configured.isBlank()) {
            return clean(configured);
        }
        if (hostname != null && !hostname.isBlank()) {
            return clean(hostname);
        }
        return "local";
    }

    /** Only characters that are safe in a header value; anything else becomes '-'. */
    private static String clean(String raw) {
        String trimmed = raw.trim();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < trimmed.length() && i < 64; i++) {
            char c = trimmed.charAt(i);
            out.append(Character.isLetterOrDigit(c) && c < 128 || c == '-' || c == '_' || c == '.' ? c : '-');
        }
        return out.toString();
    }

    public String instanceId() {
        return instanceId;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        response.setHeader(HEADER, instanceId);
        chain.doFilter(request, response);
    }
}
