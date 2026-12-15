package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void rateLimitedIs429WithRetryAfterRoundedUpToWholeSeconds() {
        ResponseEntity<Map<String, Object>> response =
                handler.rateLimited(new RateLimitExceededException("alice", 1500));

        assertThat(response.getStatusCode().value()).isEqualTo(429);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
        assertThat(response.getBody()).containsEntry("error", "rate_limited")
                .containsEntry("retryAfterMs", 1500L);
    }

    @Test
    void retryAfterIsAtLeastOneSecond() {
        ResponseEntity<Map<String, Object>> response =
                handler.rateLimited(new RateLimitExceededException("alice", 20));

        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }

    @Test
    void providerFailureIs502() {
        ResponseEntity<Map<String, Object>> response =
                handler.providerError(new ProviderException("all providers failed"));

        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(response.getBody()).containsEntry("error", "provider_error")
                .containsEntry("message", "all providers failed");
    }

    @Test
    void timeoutIs504AndCircuitOpenIs503() {
        assertThat(handler.timeout(new ProviderTimeoutException("slow")).getStatusCode().value())
                .isEqualTo(504);
        assertThat(handler.circuitOpen(new CircuitOpenException("open")).getStatusCode().value())
                .isEqualTo(503);
    }
}
