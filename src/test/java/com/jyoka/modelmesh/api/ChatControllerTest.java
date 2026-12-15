package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatControllerTest {

    private static ChatController controller(ResilientCaller caller, double failureRateA,
                                             double failureRateB, RateLimiter limiter) {
        Router router = new Router(List.of(
                new MockProvider("mock-a", 0, failureRateA, 1.0),
                new MockProvider("mock-b", 0, failureRateB, 0.5)), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000));
        return new ChatController(new ChatService(limiter, new ResponseCache(100, 60_000), gateway));
    }

    private static ChatController controller(ResilientCaller caller, double failureRateA,
                                             double failureRateB) {
        return controller(caller, failureRateA, failureRateB, new RateLimiter(1000, 1000));
    }

    @Test
    void returnsProviderAnswerWithMetadata() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0);

            ChatResponse response = controller.chat(new ChatRequest("hello", "client-1"), null, null);

            assertThat(response.text()).isEqualTo("[mock-a] echo: hello");
            assertThat(response.provider()).isEqualTo("mock-a");
            assertThat(response.latencyMs()).isGreaterThanOrEqualTo(0);
            assertThat(response.attempts()).isEqualTo(1);
            assertThat(response.failovers()).isZero();
            assertThat(response.cache()).isEqualTo("miss");
        }
    }

    @Test
    void repeatedPromptComesFromTheCache() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0);
            controller.chat(new ChatRequest("hello", "c"), null, null);

            ChatResponse again = controller.chat(new ChatRequest("hello", "c"), null, null);

            assertThat(again.cache()).isEqualTo("hit");
            assertThat(again.text()).isEqualTo("[mock-a] echo: hello");
        }
    }

    @Test
    void cacheControlNoCacheBypassesTheCache() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0);
            controller.chat(new ChatRequest("hello", "c"), null, null);

            ChatResponse fresh = controller.chat(new ChatRequest("hello", "c"), null, "No-Cache");

            assertThat(fresh.cache()).isEqualTo("bypass");
        }
    }

    @Test
    void routesToTheCheaperProviderWhenAsked() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0);

            for (int i = 0; i < 4; i++) {
                assertThat(controller.chat(new ChatRequest("prompt " + i, null), "cost", null).provider())
                        .isEqualTo("mock-b");
            }
        }
    }

    @Test
    void failsOverWhenTheFirstChoiceIsDown() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 1.0, 0.0);

            ChatResponse response = controller.chat(new ChatRequest("hello", null), null, null);

            assertThat(response.provider()).isEqualTo("mock-b");
            assertThat(response.failovers()).isEqualTo(1);
        }
    }

    @Test
    void failsOnlyWhenEveryProviderFails() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 1.0, 1.0);

            assertThatThrownBy(() -> controller.chat(new ChatRequest("hello", null), null, null))
                    .isInstanceOf(ProviderException.class)
                    .hasMessageContaining("all providers failed");
        }
    }

    @Test
    void rejectsAClientThatIsOverItsLimit() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0, new RateLimiter(1, 0.001));
            controller.chat(new ChatRequest("one", "alice"), null, null);

            assertThatThrownBy(() -> controller.chat(new ChatRequest("two", "alice"), null, null))
                    .isInstanceOf(RateLimitExceededException.class);
        }
    }

    @Test
    void rejectsBlankPrompt() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        assertThat(validator.validate(new ChatRequest("", null))).isNotEmpty();
        assertThat(validator.validate(new ChatRequest("hello", null))).isEmpty();
    }
}
