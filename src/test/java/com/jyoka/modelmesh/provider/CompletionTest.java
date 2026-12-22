package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class CompletionTest {

    @Test
    void chunksJoinBackToExactlyTheOriginalText() {
        String[] texts = {"hello world", "a  b\nc", "  leading", "trailing  ", "single", "x\n\ny z"};
        for (String text : texts) {
            assertThat(String.join("", Completion.chunks(text))).isEqualTo(text);
        }
    }

    @Test
    void chunksAreWordSizedWithTheSpaceKeptOnThePieceBefore() {
        assertThat(Completion.chunks("one two three")).isEqualTo(List.of("one ", "two ", "three"));
    }

    @Test
    void noTextGivesNoChunks() {
        assertThat(Completion.chunks("")).isEmpty();
        assertThat(Completion.chunks(null)).isEmpty();
    }

    @Test
    void estimatesAboutOneTokenPerFourCharacters() {
        assertThat(Usage.estimateTokens(null)).isEqualTo(0L);
        assertThat(Usage.estimateTokens("")).isEqualTo(0L);
        assertThat(Usage.estimateTokens("a")).isEqualTo(1L);
        assertThat(Usage.estimateTokens("abcd")).isEqualTo(1L);
        assertThat(Usage.estimateTokens("abcde")).isEqualTo(2L);
        assertThat(Usage.estimateTokens("x".repeat(400))).isEqualTo(100L);
    }

    @Test
    void usageTotalsAndNoneIsZero() {
        assertThat(new Usage(10, 5, false).totalTokens()).isEqualTo(15L);
        assertThat(Usage.NONE.totalTokens()).isEqualTo(0L);
        assertThat(Usage.NONE.estimated()).isFalse();
    }

    @Test
    void finishReasonsAreNormalized() {
        assertThat(FinishReason.normalize("end_turn")).isEqualTo("stop");
        assertThat(FinishReason.normalize("stop_sequence")).isEqualTo("stop");
        assertThat(FinishReason.normalize("max_tokens")).isEqualTo("length");
        assertThat(FinishReason.normalize("END_TURN")).isEqualTo("stop");
        assertThat(FinishReason.normalize("tool_use")).isEqualTo("other");
        assertThat(FinishReason.normalize(null)).isEqualTo("other");
    }
}
