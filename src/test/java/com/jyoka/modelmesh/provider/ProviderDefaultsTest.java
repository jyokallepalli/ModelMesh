package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.api.ChatRequest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A provider that only implements chat() still works through complete() and stream(). */
class ProviderDefaultsTest {

    private static class ChatOnly implements Provider {
        @Override
        public String name() {
            return "plain";
        }

        @Override
        public String chat(ChatRequest request) {
            return "answer to: " + request.prompt();
        }
    }

    @Test
    void completeWrapsTheTextWithAnEstimatedUsage() {
        Completion c = new ChatOnly().complete(new ChatRequest("twelve chars", "c"));

        assertThat(c.text()).isEqualTo("answer to: twelve chars");
        assertThat(c.model()).isEqualTo("plain");
        assertThat(c.finishReason()).isEqualTo("stop");
        assertThat(c.usage().estimated()).isTrue();
        assertThat(c.usage().inputTokens()).isEqualTo(Usage.estimateTokens("twelve chars"));
        assertThat(c.usage().outputTokens()).isEqualTo(Usage.estimateTokens("answer to: twelve chars"));
    }

    @Test
    void streamHandsOverTheSameTextInPieces() {
        List<String> pieces = new ArrayList<>();

        Completion c = new ChatOnly().stream(new ChatRequest("one two three", "c"), pieces::add);

        assertThat(pieces.size()).isGreaterThan(1);
        assertThat(String.join("", pieces)).isEqualTo("answer to: one two three");
        assertThat(c.text()).isEqualTo("answer to: one two three");
    }
}
