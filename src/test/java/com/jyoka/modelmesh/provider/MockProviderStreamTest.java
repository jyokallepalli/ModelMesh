package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MockProviderStreamTest {

    private static MockProvider mock() {
        MockProvider mock = new MockProvider("mock-a", 0, 0.0);
        mock.setChunkDelayMs(0);
        return mock;
    }

    @Test
    void streamsTheSameTextThatChatReturns() {
        MockProvider mock = mock();
        List<String> pieces = new ArrayList<>();

        Completion c = mock.stream(new ChatRequest("tell me a story", "c"), pieces::add);

        assertThat(pieces.size()).isGreaterThan(3);
        assertThat(String.join("", pieces)).isEqualTo(mock.chat(new ChatRequest("tell me a story", "c")));
        assertThat(c.text()).isEqualTo(String.join("", pieces));
        assertThat(c.model()).isEqualTo("mock");
        assertThat(c.usage().estimated()).isTrue();
        assertThat(c.finishReason()).isEqualTo("stop");
    }

    @Test
    void completeReportsEstimatedTokens() {
        Completion c = mock().complete(new ChatRequest("hello", "c"));

        assertThat(c.usage().inputTokens()).isEqualTo(Usage.estimateTokens("hello"));
        assertThat(c.usage().outputTokens()).isEqualTo(Usage.estimateTokens("[mock-a] echo: hello"));
        assertThat(c.usage().estimated()).isTrue();
    }

    @Test
    void anOutrightFailureHappensBeforeAnyPiece() {
        MockProvider mock = mock();
        mock.setFailureRate(1.0);
        List<String> pieces = new ArrayList<>();

        assertThatThrownBy(() -> mock.stream(new ChatRequest("hello there", "c"), pieces::add))
                .isInstanceOf(ProviderException.class).hasMessageContaining("failed");
        assertThat(pieces).isEmpty();
    }

    @Test
    void aCutStreamFailsAfterTheConfiguredNumberOfPieces() {
        MockProvider mock = mock();
        mock.setCutStreamAfter(2);
        List<String> pieces = new ArrayList<>();

        assertThatThrownBy(() -> mock.stream(new ChatRequest("one two three four", "c"), pieces::add))
                .isInstanceOf(ProviderException.class).hasMessageContaining("cut");
        assertThat(pieces.size()).isEqualTo(2);
    }

    @Test
    void cuttingAfterZeroSendsNothingAndTurningItOffRestoresStreaming() {
        MockProvider mock = mock();
        mock.setCutStreamAfter(0);
        List<String> pieces = new ArrayList<>();
        assertThatThrownBy(() -> mock.stream(new ChatRequest("hello", "c"), pieces::add))
                .isInstanceOf(ProviderException.class);
        assertThat(pieces).isEmpty();

        mock.setCutStreamAfter(-1);
        mock.stream(new ChatRequest("hello", "c"), pieces::add);
        assertThat(pieces.size()).isGreaterThan(0);
    }

    @Test
    void piecesArriveOneChunkDelayApart() {
        MockProvider mock = new MockProvider("mock-a", 0, 0.0);
        mock.setChunkDelayMs(40);
        long start = System.nanoTime();

        mock.stream(new ChatRequest("a b c d", "c"), piece -> { });

        long ms = (System.nanoTime() - start) / 1_000_000;
        // "[mock-a] echo: a b c d" is 6 pieces, so 5 pauses of 40 ms
        assertThat(ms).isGreaterThanOrEqualTo(150L);
    }
}
