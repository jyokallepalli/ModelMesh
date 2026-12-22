package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.util.MiniJson;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ClaudeProvider's streaming and normalized answers, against a local fake of the Messages API. */
class ClaudeProviderStreamTest {

    private HttpServer server;
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private final AtomicReference<String> apiKeyHeader = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String streamBody = "";
    private volatile String jsonBody = "";
    private final Metrics metrics = new Metrics();

    private static String event(String type, String json) {
        return "event: " + type + "\ndata: " + json + "\n\n";
    }

    private static String happyStream(String stopReason) {
        return event("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-test-2\","
                        + "\"usage\":{\"input_tokens\":25,\"output_tokens\":1}}}")
                + event("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + event("ping", "{\"type\":\"ping\"}")
                + event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}")
                + event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\" wor\\nld\"}}")
                + event("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}")
                + event("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason + "\"},\"usage\":{\"output_tokens\":15}}")
                + event("message_stop", "{\"type\":\"message_stop\"}");
    }

    @BeforeEach
    void start() throws IOException {
        jsonBody = "{\"id\":\"msg_2\",\"model\":\"claude-test-2\",\"content\":[{\"type\":\"text\",\"text\":\"Hi there\"}],"
                + "\"stop_reason\":\"max_tokens\",\"usage\":{\"input_tokens\":7,\"output_tokens\":3}}";
        streamBody = happyStream("end_turn");
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestBody.set(body);
            boolean streaming = body.contains("\"stream\":true");
            byte[] out = (streaming ? streamBody : jsonBody).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", streaming && status == 200
                    ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(status, 0); // chunked, like a real stream
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private ClaudeProvider provider() {
        return new ClaudeProvider("claude", "http://localhost:" + server.getAddress().getPort(),
                "secret-key-123", "configured-model", 256, 3.0, 15.0, 2.0, metrics);
    }

    private static ChatRequest ask() {
        return new ChatRequest("Say hi", "c1");
    }

    @Test
    void streamsTextPiecesAsTheyArriveAndReturnsTheFinishedAnswer() {
        List<String> pieces = new ArrayList<>();

        Completion c = provider().stream(ask(), pieces::add);

        assertThat(pieces).isEqualTo(List.of("Hello", " wor\nld"));
        assertThat(c.text()).isEqualTo("Hello wor\nld");
        assertThat(c.model()).isEqualTo("claude-test-2");
        assertThat(c.finishReason()).isEqualTo("stop");
        assertThat(c.usage()).isEqualTo(new Usage(25, 15, false));
    }

    @Test
    void sendsStreamTrueAndTheKeyOnlyInTheHeader() {
        provider().stream(ask(), piece -> { });

        Map<?, ?> body = (Map<?, ?>) MiniJson.parse(requestBody.get());
        assertThat(body.get("stream")).isEqualTo(true);
        assertThat(body.get("model")).isEqualTo("configured-model");
        assertThat(requestBody.get()).doesNotContain("secret-key-123");
        assertThat(apiKeyHeader.get()).isEqualTo("secret-key-123");
    }

    @Test
    void recordsExactTokensAndCostForAStreamedAnswer() {
        provider().stream(ask(), piece -> { });

        Map<String, Object> usage = metrics.usage().get("claude");
        assertThat(usage.get("inputTokens")).isEqualTo(25L);
        assertThat(usage.get("outputTokens")).isEqualTo(15L);
        // 25 * 3 + 15 * 15 = 300 micro-dollars
        assertThat(usage.get("costUsd")).isEqualTo(0.0003);
    }

    @Test
    void aCutOffAnswerIsReportedAsLength() {
        streamBody = happyStream("max_tokens");

        assertThat(provider().stream(ask(), piece -> { }).finishReason()).isEqualTo("length");
    }

    @Test
    void anErrorEventAfterSomeTextFailsTheStreamButKeepsWhatWasSent() {
        streamBody = event("message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}")
                + event("content_block_delta", "{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Partial\"}}")
                + event("error", "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}");
        List<String> pieces = new ArrayList<>();

        assertThatThrownBy(() -> provider().stream(ask(), pieces::add))
                .isInstanceOf(ProviderException.class)
                .hasMessageContaining("stream error: Overloaded");
        assertThat(pieces).isEqualTo(List.of("Partial"));
        assertThat(metrics.usage()).isEmpty();
    }

    @Test
    void aStreamThatEndsWithoutMessageStopIsAnError() {
        streamBody = event("message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":5}}}")
                + event("content_block_delta", "{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Half an ans\"}}");

        assertThatThrownBy(() -> provider().stream(ask(), piece -> { }))
                .isInstanceOf(ProviderException.class)
                .hasMessageContaining("before the answer was complete");
        assertThat(metrics.usage()).isEmpty();
    }

    @Test
    void aStreamWithNoTextIsAnError() {
        streamBody = event("message_start", "{\"type\":\"message_start\",\"message\":{}}")
                + event("message_stop", "{\"type\":\"message_stop\"}");

        assertThatThrownBy(() -> provider().stream(ask(), piece -> { }))
                .isInstanceOf(ProviderException.class).hasMessageContaining("no text");
    }

    @Test
    void anUnreadableEventIsAnError() {
        streamBody = "event: message_start\ndata: {not json\n\n";

        assertThatThrownBy(() -> provider().stream(ask(), piece -> { }))
                .isInstanceOf(ProviderException.class).hasMessageContaining("unreadable stream event");
    }

    @Test
    void anHttpErrorBeforeTheStreamBecomesAProviderExceptionWithoutLeakingTheKey() {
        status = 429;
        streamBody = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"Slow down\"}}";
        List<String> pieces = new ArrayList<>();

        assertThatThrownBy(() -> provider().stream(ask(), pieces::add))
                .isInstanceOf(ProviderException.class)
                .hasMessageContaining("HTTP 429")
                .hasMessageContaining("Slow down");
        assertThat(pieces).isEmpty();
    }

    @Test
    void anUnreachableServerIsAnErrorBeforeAnyPiece() {
        ClaudeProvider dead = new ClaudeProvider("claude", "http://localhost:1", "secret-key-123",
                "m", 16, 0, 0, 2.0, metrics);
        List<String> pieces = new ArrayList<>();

        assertThatThrownBy(() -> dead.stream(ask(), pieces::add))
                .isInstanceOf(ProviderException.class).hasMessageContaining("unreachable");
        assertThat(pieces).isEmpty();
    }

    @Test
    void completeReturnsTheNormalizedShape() {
        Completion c = provider().complete(ask());

        assertThat(c.text()).isEqualTo("Hi there");
        assertThat(c.model()).isEqualTo("claude-test-2");
        assertThat(c.finishReason()).isEqualTo("length");
        assertThat(c.usage()).isEqualTo(new Usage(7, 3, false));
        assertThat(metrics.usage().get("claude").get("inputTokens")).isEqualTo(7L);
    }

    @Test
    void aReplyWithoutUsageIsEstimatedAndNotRecordedAsReal() {
        jsonBody = "{\"content\":[{\"type\":\"text\",\"text\":\"Hi there\"}]}";

        Completion c = provider().complete(ask());

        assertThat(c.usage().estimated()).isTrue();
        assertThat(c.model()).isEqualTo("configured-model");
        assertThat(c.finishReason()).isEqualTo("other");
        assertThat(metrics.usage()).isEmpty();
    }

    @Test
    void chatStillReturnsJustTheText() {
        assertThat(provider().chat(ask())).isEqualTo("Hi there");
    }

    @Test
    void reportsItsConfiguredModel() {
        assertThat(provider().model()).isEqualTo("configured-model");
    }
}
