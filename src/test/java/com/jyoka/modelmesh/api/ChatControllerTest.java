package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ChatControllerTest {

    private static ChatController controller(ResilientCaller caller, double failureRateA,
                                             double failureRateB) {
        Router router = new Router(List.of(
                new MockProvider("mock-a", 0, failureRateA, 1.0),
                new MockProvider("mock-b", 0, failureRateB, 0.5)), "round-robin");
        return new ChatController(new Gateway(router, caller, new CircuitBreakers(5, 60_000)));
    }

    @Test
    void returnsProviderAnswerWithMetadata() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0);

            ChatResponse response = controller.chat(new ChatRequest("hello", "client-1"), null);

            assertThat(response.text()).isEqualTo("[mock-a] echo: hello");
            assertThat(response.provider()).isEqualTo("mock-a");
            assertThat(response.latencyMs()).isGreaterThanOrEqualTo(0);
            assertThat(response.attempts()).isEqualTo(1);
            assertThat(response.failovers()).isZero();
        }
    }

    @Test
    void spreadsRequestsAcrossBothProviders() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0);

            Map<String, Integer> counts = new HashMap<>();
            for (int i = 0; i < 10; i++) {
                String provider = controller.chat(new ChatRequest("hi", null), null).provider();
                counts.merge(provider, 1, Integer::sum);
            }

            assertThat(counts).containsEntry("mock-a", 5).containsEntry("mock-b", 5);
        }
    }

    @Test
    void routesToTheCheaperProviderWhenAsked() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 0.0, 0.0);

            for (int i = 0; i < 4; i++) {
                assertThat(controller.chat(new ChatRequest("hi", null), "cost").provider())
                        .isEqualTo("mock-b");
            }
        }
    }

    @Test
    void failsOverWhenTheFirstChoiceIsDown() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 1.0, 0.0);

            ChatResponse response = controller.chat(new ChatRequest("hello", null), null);

            assertThat(response.provider()).isEqualTo("mock-b");
            assertThat(response.failovers()).isEqualTo(1);
        }
    }

    @Test
    void failsOnlyWhenEveryProviderFails() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatController controller = controller(caller, 1.0, 1.0);

            assertThatThrownBy(() -> controller.chat(new ChatRequest("hello", null), null))
                    .isInstanceOf(ProviderException.class)
                    .hasMessageContaining("all providers failed");
        }
    }

    @Test
    void rejectsBlankPrompt() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        assertThat(validator.validate(new ChatRequest("", null))).isNotEmpty();
        assertThat(validator.validate(new ChatRequest("hello", null))).isEmpty();
    }
}
