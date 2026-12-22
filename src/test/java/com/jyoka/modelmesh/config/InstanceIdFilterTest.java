package com.jyoka.modelmesh.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class InstanceIdFilterTest {

    @Test
    void everyResponseNamesTheInstanceThatAnsweredIt() throws Exception {
        InstanceIdFilter filter = new InstanceIdFilter("gateway-7");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/metrics");
        request.setRequestURI("/metrics");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getHeader("X-Served-By")).isEqualTo("gateway-7");
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void theConfiguredNameWinsThenTheHostNameThenLocal() {
        assertThat(InstanceIdFilter.resolve("a", "pod-1")).isEqualTo("a");
        assertThat(InstanceIdFilter.resolve("", "pod-1")).isEqualTo("pod-1");
        assertThat(InstanceIdFilter.resolve(null, "pod-1")).isEqualTo("pod-1");
        assertThat(InstanceIdFilter.resolve("  ", null)).isEqualTo("local");
        assertThat(InstanceIdFilter.resolve(null, "")).isEqualTo("local");
    }

    @Test
    void unsafeCharactersCannotSplitTheHeader() {
        assertThat(InstanceIdFilter.resolve("bad\r\nX-Evil: 1", null)).doesNotContain("\r").doesNotContain("\n")
                .doesNotContain(" ").doesNotContain(":");
        assertThat(InstanceIdFilter.resolve("x".repeat(500), null)).hasSize(64);
    }
}
