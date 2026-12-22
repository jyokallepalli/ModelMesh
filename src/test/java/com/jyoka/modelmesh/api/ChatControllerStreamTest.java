package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import com.jyoka.modelmesh.util.MiniJson;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/** The /v1/chat/stream endpoint, called directly with a mock servlet response. */
class ChatControllerStreamTest {

    private final MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final MockProvider b = new MockProvider("mock-b", 0, 0.0, 0.5);
    private final Metrics metrics = new Metrics();

    ChatControllerStreamTest() {
        a.setChunkDelayMs(0);
        b.setChunkDelayMs(0);
    }

    private ChatController controller(ResilientCaller caller, RateLimiter limiter) {
        Router router = new Router(List.of(a, b), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
        return new ChatController(new ChatService(limiter, new ResponseCache(100, 60_000), gateway, metrics));
    }

    private static MockHttpServletResponse call(ChatController controller, String prompt, String cacheControl,
                                                Caller caller) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        controller.stream(new ChatRequest(prompt, "c"), null, cacheControl, caller, response);
        return response;
    }

    /** The events of an SSE body as {name, json} pairs, in order. */
    private static List<String[]> events(String body) {
        List<String[]> out = new ArrayList<>();
        for (String frame : body.split("\n\n")) {
            if (frame.isBlank()) {
                continue;
            }
            String[] lines = frame.split("\n");
            out.add(new String[] {lines[0].substring("event: ".length()), lines[1].substring("data: ".length())});
        }
        return out;
    }

    private static Map<?, ?> json(String text) {
        return (Map<?, ?>) MiniJson.parse(text);
    }

    @Test
    void streamsMetaThenDeltasThenDone() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            MockHttpServletResponse response = call(controller(caller, new RateLimiter(1000, 1000)), "hello big world", null, null);

            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentType()).startsWith("text/event-stream");
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-cache");
            List<String[]> events = events(response.getContentAsString());
            assertThat(events.get(0)[0]).isEqualTo("meta");
            assertThat(json(events.get(0)[1]).get("provider")).isEqualTo("mock-a");
            assertThat(json(events.get(0)[1]).get("model")).isEqualTo("mock");
            assertThat(events.get(events.size() - 1)[0]).isEqualTo("done");

            StringBuilder text = new StringBuilder();
            for (String[] event : events) {
                if (event[0].equals("delta")) {
                    text.append(json(event[1]).get("text"));
                }
            }
            assertThat(text.toString()).isEqualTo("[mock-a] echo: hello big world");

            Map<?, ?> done = json(events.get(events.size() - 1)[1]);
            assertThat(done.get("provider")).isEqualTo("mock-a");
            assertThat(done.get("cache")).isEqualTo("miss");
            assertThat(done.get("finishReason")).isEqualTo("stop");
            assertThat(done.get("failovers")).isEqualTo(0.0);
            Map<?, ?> usage = (Map<?, ?>) done.get("usage");
            assertThat(usage.get("inputTokens")).isEqualTo((double) ((("hello big world").length() + 3) / 4));
            assertThat(usage.get("estimated")).isEqualTo(true);
        }
    }

    @Test
    void textWithQuotesAndNewlinesSurvivesTheRoundTrip() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            String prompt = "say \"hi\"\nthen a tab\there and a backslash \\ done";
            MockHttpServletResponse response = call(controller(caller, new RateLimiter(1000, 1000)), prompt, null, null);

            StringBuilder text = new StringBuilder();
            for (String[] event : events(response.getContentAsString())) {
                if (event[0].equals("delta")) {
                    text.append(json(event[1]).get("text"));
                }
            }
            assertThat(text.toString()).isEqualTo("[mock-a] echo: " + prompt);
        }
    }

    @Test
    void aCacheHitIsStreamedAsOnePieceWithZeroTokens() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, new RateLimiter(1000, 1000));
            call(controller, "hello big world", null, null);

            List<String[]> events = events(call(controller, "hello big world", null, null).getContentAsString());

            assertThat(events.size()).isEqualTo(3); // meta, one delta, done
            Map<?, ?> done = json(events.get(2)[1]);
            assertThat(done.get("cache")).isEqualTo("hit");
            assertThat(((Map<?, ?>) done.get("usage")).get("inputTokens")).isEqualTo(0.0);
        }
    }

    @Test
    void aFailureBeforeTheFirstPieceIsAnOrdinaryHttpError() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            a.setFailureRate(1.0);
            b.setFailureRate(1.0);

            MockHttpServletResponse response = call(controller(caller, new RateLimiter(1000, 1000)), "hello", null, null);

            assertThat(response.getStatus()).isEqualTo(502);
            assertThat(response.getContentType()).startsWith("application/json");
            assertThat(json(response.getContentAsString()).get("error")).isEqualTo("provider_error");
            assertThat(response.getContentAsString()).doesNotContain("event:");
        }
    }

    @Test
    void aRateLimitedStreamGets429WithRetryAfter() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, new RateLimiter(1, 0.0001));
            call(controller, "first", null, null);

            MockHttpServletResponse response = call(controller, "second", null, null);

            assertThat(response.getStatus()).isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isNotNull();
            assertThat(json(response.getContentAsString()).get("error")).isEqualTo("rate_limited");
        }
    }

    @Test
    void aFailureAfterTheFirstPieceIsAnErrorEventAndNoDoneEvent() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            a.setCutStreamAfter(2);
            b.setCutStreamAfter(2);

            MockHttpServletResponse response = call(controller(caller, new RateLimiter(1000, 1000)),
                    "one two three four", null, null);

            assertThat(response.getStatus()).isEqualTo(200); // already sent with the first piece
            List<String[]> events = events(response.getContentAsString());
            assertThat(events.get(0)[0]).isEqualTo("meta");
            assertThat(events.get(1)[0]).isEqualTo("delta");
            assertThat(events.get(2)[0]).isEqualTo("delta");
            String[] last = events.get(events.size() - 1);
            assertThat(last[0]).isEqualTo("error");
            assertThat(json(last[1]).get("error")).isEqualTo("stream_interrupted");
            assertThat(response.getContentAsString()).doesNotContain("event: done");
        }
    }

    @Test
    void theAuthenticatedTenantIsUsedForTheCacheAndTheTokenCount() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, new RateLimiter(1000, 1000));
            Caller acme = new Caller("acme", Role.USER);
            Caller globex = new Caller("globex", Role.USER);

            call(controller, "hello big world", null, acme);
            Map<?, ?> other = json(events(call(controller, "hello big world", null, globex)
                    .getContentAsString()).stream().filter(e -> e[0].equals("done")).findFirst().get()[1]);

            assertThat(other.get("cache")).isEqualTo("miss");
            assertThat(metrics.tokensByTenant().keySet()).isEqualTo(java.util.Set.of("acme", "globex"));
        }
    }

    @Test
    void noCacheHeaderMakesAFreshStream() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, new RateLimiter(1000, 1000));
            call(controller, "hello big world", null, null);

            List<String[]> events = events(call(controller, "hello big world", "no-cache", null).getContentAsString());

            assertThat(json(events.get(events.size() - 1)[1]).get("cache")).isEqualTo("bypass");
        }
    }

    @Test
    void theNormalEndpointNowReportsModelUsageAndFinishReason() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatResponse response = controller(caller, new RateLimiter(1000, 1000))
                    .chat(new ChatRequest("hello", "c"), null, null);

            assertThat(response.model()).isEqualTo("mock");
            assertThat(response.finishReason()).isEqualTo("stop");
            assertThat(response.usage().estimated()).isTrue();
            assertThat(response.usage().totalTokens()).isGreaterThan(0L);
        }
    }
}
