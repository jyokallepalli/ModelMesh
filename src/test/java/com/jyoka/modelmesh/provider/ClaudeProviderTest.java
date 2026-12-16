package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.util.MiniJson;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runs ClaudeProvider against a local fake of the Messages API. No network, no key. */
class ClaudeProviderTest {

    private HttpServer server;
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> apiKeyHeader = new AtomicReference<>();
    private final AtomicReference<String> versionHeader = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String responseBody;
    private final Metrics metrics = new Metrics();

    @BeforeEach
    void start() throws IOException {
        responseBody = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"Hello \"},{\"type\":\"text\",\"text\":\"there\\nfriend\"}],"
                + "\"usage\":{\"input_tokens\":1000,\"output_tokens\":500}}";
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            versionHeader.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private ClaudeProvider provider(double inPrice, double outPrice) {
        return new ClaudeProvider("claude", "http://localhost:" + server.getAddress().getPort() + "/",
                "secret-key-123", "test-model", 256, inPrice, outPrice, 2.0, metrics);
    }

    @Test
    void sendsTheExpectedRequestAndReturnsTheJoinedText() {
        String reply = provider(0, 0).chat(new ChatRequest("Say \"hi\"\nplease", "c1"));

        assertThat(reply).isEqualTo("Hello there\nfriend");
        assertThat(path.get()).isEqualTo("/v1/messages");
        assertThat(apiKeyHeader.get()).isEqualTo("secret-key-123");
        assertThat(versionHeader.get()).isEqualTo("2023-06-01");
        Map<?, ?> body = (Map<?, ?>) MiniJson.parse(requestBody.get());
        assertThat(body.get("model")).isEqualTo("test-model");
        assertThat(body.get("max_tokens")).isEqualTo(256.0);
        Map<?, ?> message = (Map<?, ?>) ((java.util.List<?>) body.get("messages")).get(0);
        assertThat(message.get("role")).isEqualTo("user");
        assertThat(message.get("content")).isEqualTo("Say \"hi\"\nplease");
    }

    @Test
    void recordsTokensAndCostFromTheConfiguredPrices() {
        // $3 per million input tokens and $15 per million output tokens:
        // 1000 * 3 + 500 * 15 = 10,500 micro-dollars = $0.0105
        provider(3.0, 15.0).chat(new ChatRequest("hi", null));

        Map<String, Object> usage = metrics.usage().get("claude");
        assertThat(usage.get("inputTokens")).isEqualTo(1000L);
        assertThat(usage.get("outputTokens")).isEqualTo(500L);
        assertThat((Double) usage.get("costUsd")).isEqualTo(0.0105);
    }

    @Test
    void reportsItsCostForRouting() {
        assertThat(provider(0, 0).costPerRequest()).isEqualTo(2.0);
        assertThat(provider(0, 0).name()).isEqualTo("claude");
    }

    @Test
    void anHttpErrorBecomesAProviderExceptionWithoutLeakingTheKey() {
        status = 429;
        responseBody = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}";

        assertThatThrownBy(() -> provider(0, 0).chat(new ChatRequest("hi", null)))
                .isInstanceOf(ProviderException.class)
                .hasMessageContaining("429")
                .hasMessageContaining("slow down")
                .hasMessageNotContaining("secret-key-123");
        assertThat(metrics.usage()).isEmpty();
    }

    @Test
    void aReplyWithNoTextIsAnError() {
        responseBody = "{\"content\":[],\"usage\":{\"input_tokens\":1,\"output_tokens\":0}}";

        assertThatThrownBy(() -> provider(0, 0).chat(new ChatRequest("hi", null)))
                .isInstanceOf(ProviderException.class).hasMessageContaining("no text");
    }

    @Test
    void anUnreadableReplyIsAnError() {
        responseBody = "this is not json";

        assertThatThrownBy(() -> provider(0, 0).chat(new ChatRequest("hi", null)))
                .isInstanceOf(ProviderException.class).hasMessageContaining("unreadable");
    }

    @Test
    void anUnreachableServerIsAnError() {
        server.stop(0);

        assertThatThrownBy(() -> provider(0, 0).chat(new ChatRequest("hi", null)))
                .isInstanceOf(ProviderException.class).hasMessageContaining("unreachable");
    }
}
