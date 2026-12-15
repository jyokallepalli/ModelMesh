package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

class ChatControllerTest {

    @Test
    void returnsProviderAnswerWithMetadata() {
        ChatController controller = new ChatController(new MockProvider("mock-a", 0, 0.0));

        ChatResponse response = controller.chat(new ChatRequest("hello", "client-1"));

        assertThat(response.text()).isEqualTo("[mock-a] echo: hello");
        assertThat(response.provider()).isEqualTo("mock-a");
        assertThat(response.latencyMs()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void propagatesProviderFailure() {
        ChatController controller = new ChatController(new MockProvider("mock-a", 0, 1.0));

        assertThatThrownBy(() -> controller.chat(new ChatRequest("hello", null)))
                .isInstanceOf(ProviderException.class);
    }

    @Test
    void rejectsBlankPrompt() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        assertThat(validator.validate(new ChatRequest("", null))).isNotEmpty();
        assertThat(validator.validate(new ChatRequest("hello", null))).isEmpty();
    }
}
