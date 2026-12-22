package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.DeadlineExceededException;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.InvalidRequestException;
import com.jyoka.modelmesh.routing.NoCapableProviderException;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import com.jyoka.modelmesh.util.MiniJson;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/** The capability, budget and deadline headers on /v1/chat and /v1/chat/stream. */
class ChatControllerPolicyTest {

    private final Metrics metrics = new Metrics();
    private final MockProvider fast = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final MockProvider cheap = new MockProvider("mock-b", 0, 0.0, 0.5);

    ChatControllerPolicyTest() {
        fast.setProfile(new ProviderProfile(Set.of("chat", "reasoning"), 0, 3.0, 15.0, 0, Set.of(), 0));
        cheap.setProfile(new ProviderProfile(Set.of("chat", "long-context"), 0, 0.5, 2.5, 0, Set.of(), 0));
        fast.setChunkDelayMs(0);
        cheap.setChunkDelayMs(0);
    }

    private ChatController controller(ResilientCaller caller, MockProvider... slowOverrides) {
        Router router = new Router(List.of(fast, cheap), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
        return new ChatController(new ChatService(new RateLimiter(1000, 1000), new ResponseCache(100, 60_000),
                gateway, metrics));
    }

    private static ChatRequest ask(String prompt) {
        return new ChatRequest(prompt, "c");
    }

    private static Caller user() {
        return new Caller("acme", Role.USER);
    }

    @Test
    void theRequireHeaderChoosesTheProviderAndTheResponseShowsTheCost() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            ChatResponse reasoning = controller.chat(ask("think hard"), null, null, "reasoning", null, null, user());
            ChatResponse longContext = controller.chat(ask("think long"), null, null, "long-context", null, null, user());

            assertThat(reasoning.provider()).isEqualTo("mock-a");
            assertThat(longContext.provider()).isEqualTo("mock-b");
            double expected = (reasoning.usage().inputTokens() * 3.0 + reasoning.usage().outputTokens() * 15.0) / 1_000_000.0;
            assertThat(reasoning.costUsd()).isEqualTo(expected);
        }
    }

    @Test
    void theBudgetHeaderPicksAProviderThatFitsIt() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            // Estimated for a short prompt: mock-a about $0.0038, mock-b about $0.00064.
            ChatResponse response = controller.chat(ask("short"), null, null, null, "0.001", null, user());

            assertThat(response.provider()).isEqualTo("mock-b");
        }
    }

    @Test
    void anImpossibleRequestThrowsSoTheAdviceCanAnswer422() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            assertThatThrownBy(() -> controller.chat(ask("x"), null, null, "reasoning,long-context", null, null, user()))
                    .isInstanceOf(NoCapableProviderException.class);
            ApiExceptionHandler.Rendered rendered = ApiExceptionHandler.describe(new NoCapableProviderException("why"));
            assertThat(rendered.status()).isEqualTo(422);
            assertThat(rendered.code()).isEqualTo("no_capable_provider");
        }
    }

    @Test
    void badHeaderValuesAreRejectedAs400BeforeAnythingElseHappens() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            assertThatThrownBy(() -> controller.chat(ask("x"), null, null, null, "free", null, user()))
                    .isInstanceOf(InvalidRequestException.class);
            assertThatThrownBy(() -> controller.chat(ask("x"), null, null, null, null, "-3", user()))
                    .isInstanceOf(InvalidRequestException.class);
            assertThat(metrics.totalRequests()).isZero();
            assertThat(ApiExceptionHandler.describe(new InvalidRequestException("bad")).status()).isEqualTo(400);
        }
    }

    @Test
    void theDeadlineHeaderBoundsTheWholeRequest() {
        MockProvider slow = new MockProvider("slow", 500, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(5000, 1, 1, 10)) {
            Router router = new Router(List.of(slow), "round-robin");
            Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
            ChatController controller = new ChatController(new ChatService(new RateLimiter(1000, 1000),
                    new ResponseCache(100, 60_000), gateway, metrics));

            assertThatThrownBy(() -> controller.chat(ask("x"), null, null, null, null, "100", user()))
                    .isInstanceOf(DeadlineExceededException.class);
            ApiExceptionHandler.Rendered rendered = ApiExceptionHandler.describe(new DeadlineExceededException("late"));
            assertThat(rendered.status()).isEqualTo(504);
            assertThat(rendered.code()).isEqualTo("deadline_exceeded");
        }
    }

    @Test
    void theOldFourArgumentFormStillWorks() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            assertThat(controller.chat(ask("legacy call"), "cost", null, user()).provider()).isEqualTo("mock-b");
            assertThat(controller.chat(ask("legacy call two"), null, null).text()).contains("legacy call two");
        }
    }

    @Test
    void aStreamThatCannotBeServedIsA422WithAJsonErrorAndNoEventStream() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);
            MockHttpServletResponse response = new MockHttpServletResponse();

            controller.stream(ask("x"), null, null, "telepathy", null, null, user(), response);

            assertThat(response.getStatus()).isEqualTo(422);
            assertThat(response.getContentType()).startsWith("application/json");
            Map<?, ?> body = (Map<?, ?>) MiniJson.parse(response.getContentAsString());
            assertThat(body.get("error")).isEqualTo("no_capable_provider");
            assertThat(String.valueOf(body.get("message"))).contains("telepathy");
        }
    }

    @Test
    void aBadHeaderOnAStreamIsA400WithAJsonError() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            MockHttpServletResponse response = new MockHttpServletResponse();

            controller(caller).stream(ask("x"), null, null, null, null, "soon", user(), response);

            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(String.valueOf(((Map<?, ?>) MiniJson.parse(response.getContentAsString())).get("error")))
                    .isEqualTo("invalid_request");
        }
    }

    @Test
    void aStreamHonoursTheRequireHeaderAndReportsCostInTheDoneEvent() throws Exception {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            MockHttpServletResponse response = new MockHttpServletResponse();

            controller(caller).stream(ask("stream thinking"), null, null, "reasoning", null, null, user(), response);

            String body = response.getContentAsString();
            assertThat(body).contains("\"provider\":\"mock-a\"");
            String done = body.substring(body.indexOf("event: done"));
            assertThat(done).contains("\"costUsd\":");
            assertThat(done).doesNotContain("\"costUsd\":0.0}");
        }
    }

    @Test
    void aBusyProviderIsServiceUnavailable() {
        assertThat(ApiExceptionHandler.describe(new com.jyoka.modelmesh.provider.ProviderBusyException("full")).status())
                .isEqualTo(503);
        assertThat(CircuitOpenException.class.isAssignableFrom(com.jyoka.modelmesh.provider.ProviderBusyException.class)).isTrue();
    }
}
