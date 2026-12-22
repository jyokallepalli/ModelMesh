package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Talks to the real Anthropic API. It is skipped unless the ANTHROPIC_API_KEY environment variable
 * is set, so CI and normal builds never call it. Each test sends one tiny prompt (at most 64 output
 * tokens), so a run costs a fraction of a cent. Set MESH_LIVE_MODEL to try another model.
 */
@EnabledIfEnvironmentVariable(named = "ANTHROPIC_API_KEY", matches = ".+")
class ClaudeLiveTest {

    private static ClaudeProvider provider(Metrics metrics) {
        String model = System.getenv("MESH_LIVE_MODEL");
        return new ClaudeProvider("claude", "https://api.anthropic.com", System.getenv("ANTHROPIC_API_KEY"),
                model == null || model.isBlank() ? "claude-haiku-5-5" : model, 64, 0, 0, 2.0, metrics);
    }

    private static ChatRequest ping() {
        return new ChatRequest("Reply with the single word: pong", "live");
    }

    @Test
    void completeReturnsTextAndExactTokenCounts() {
        Metrics metrics = new Metrics();

        Completion c = provider(metrics).complete(ping());

        assertThat(c.text()).isNotBlank();
        assertThat(c.usage().estimated()).isFalse();
        assertThat(c.usage().inputTokens()).isGreaterThan(0L);
        assertThat(c.usage().outputTokens()).isGreaterThan(0L);
        assertThat(c.finishReason()).isNotBlank();
        assertThat(metrics.usage().get("claude")).isNotNull();
    }

    @Test
    void streamDeliversPiecesThatJoinToTheFinalText() {
        Metrics metrics = new Metrics();
        List<String> pieces = new ArrayList<>();

        Completion c = provider(metrics).stream(ping(), pieces::add);

        assertThat(pieces).isNotEmpty();
        assertThat(String.join("", pieces)).isEqualTo(c.text());
        assertThat(c.usage().estimated()).isFalse();
        assertThat(c.usage().outputTokens()).isGreaterThan(0L);
    }
}
