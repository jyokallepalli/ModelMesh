package com.jyoka.modelmesh.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.metrics.Metrics;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ApiKeyAuthFilterTest {

    private static final String USER_KEY = "user-key-123";
    private static final String ADMIN_KEY = "admin-key-456";
    private static final ApiKeyStore STORE = ApiKeyStore.parse(
            "acme:user:" + ApiKeyStore.hash(USER_KEY) + ",ops:admin:" + ApiKeyStore.hash(ADMIN_KEY));

    private final Metrics metrics = new Metrics();
    private final ApiKeyAuthFilter on = AuthConfig.create(true, STORE, Set.of("/metrics"), metrics);
    private final ApiKeyAuthFilter off = AuthConfig.create(false, STORE, Set.of("/metrics"), metrics);

    private static MockHttpServletRequest request(String method, String path, String bearer) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRequestURI(path);
        if (bearer != null) {
            request.addHeader("Authorization", "Bearer " + bearer);
        }
        return request;
    }

    @Test
    void whenOffEverythingPassesWithNoKeyAndNoCaller() throws Exception {
        MockHttpServletRequest request = request("POST", "/admin/providers/mock-a/failure-rate", null);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        off.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(request.getAttribute(Caller.ATTRIBUTE)).isNull();
    }

    @Test
    void validUserKeyPassesAndTheCallerIsAttached() throws Exception {
        MockHttpServletRequest request = request("POST", "/v1/chat", USER_KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(request.getAttribute(Caller.ATTRIBUTE)).isEqualTo(new Caller("acme", Role.USER));
    }

    @Test
    void aCallerAttributeSetByTheClientSideCannotBeForged() throws Exception {
        // an attribute is set by code on the server; a header named like it is just a header
        MockHttpServletRequest request = request("POST", "/v1/chat", null);
        request.addHeader(Caller.ATTRIBUTE, "ops");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void missingKeyGets401WithAChallengeAndJson() throws Exception {
        MockHttpServletRequest request = request("POST", "/v1/chat", null);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString()).contains("\"error\":\"unauthorized\"").contains("required");
        assertThat(chain.getRequest()).isNull();
        assertThat(metrics.authRejections()).containsEntry("missing_key", 1L);
    }

    @Test
    void wrongKeyGets401AndIsCountedSeparately() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request("POST", "/v1/chat", "wrong"), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("not valid");
        assertThat(chain.getRequest()).isNull();
        assertThat(metrics.authRejections()).containsEntry("invalid_key", 1L);
    }

    @Test
    void userKeyOnAnAdminPathGets403() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request("POST", "/admin/metrics/reset", USER_KEY), response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("\"error\":\"forbidden\"");
        assertThat(chain.getRequest()).isNull();
        assertThat(metrics.authRejections()).containsEntry("forbidden", 1L);
    }

    @Test
    void adminKeyOnAnAdminPathPasses() throws Exception {
        MockHttpServletRequest request = request("POST", "/admin/metrics/reset", ADMIN_KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(request.getAttribute(Caller.ATTRIBUTE)).isEqualTo(new Caller("ops", Role.ADMIN));
    }

    @Test
    void metricsStaysPublicSoPrometheusCanScrape() throws Exception {
        MockHttpServletRequest request = request("GET", "/metrics", null);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(request.getAttribute(Caller.ATTRIBUTE)).isNull();
    }

    @Test
    void aTrickPathGets400AndNeverEchoesTheInput() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        on.doFilter(request("POST", "/admin;secret-marker/metrics/reset", ADMIN_KEY), response, chain);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).doesNotContain("secret-marker");
        assertThat(chain.getRequest()).isNull();
        assertThat(metrics.authRejections()).containsEntry("bad_path", 1L);
    }

    @Test
    void theKeyIsNeverEchoedInAnErrorBody() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        on.doFilter(request("POST", "/v1/chat", "my-wrong-key-marker"), response, new MockFilterChain());

        assertThat(response.getContentAsString()).doesNotContain("my-wrong-key-marker");
    }
}
