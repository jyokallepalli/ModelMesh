package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.provider.Usage;
import org.junit.jupiter.api.Test;

class ChatResponseCodecTest {

    @Test
    void aResponseSurvivesTheRoundTripUnchanged() {
        ChatResponse original = new ChatResponse("line one\nline \"two\" \u00e9\u4e2d", "mock-a", 146, 2, 1, "miss",
                "mock", new Usage(12, 34, true), "stop", 8.1E-5);

        ChatResponse back = ChatResponseCodec.fromJson(ChatResponseCodec.toJson(original));

        assertThat(back).isEqualTo(original);
    }

    @Test
    void zeroUsageAndCostRoundTrip() {
        ChatResponse original = new ChatResponse("hi", "p", 0, 1, 0, "hit", "m", Usage.NONE, "length", 0.0);

        assertThat(ChatResponseCodec.fromJson(ChatResponseCodec.toJson(original))).isEqualTo(original);
    }

    @Test
    void missingFieldsAreTolerated() {
        ChatResponse back = ChatResponseCodec.fromJson("{\"text\":\"only text\"}");

        assertThat(back.text()).isEqualTo("only text");
        assertThat(back.attempts()).isZero();
        assertThat(back.usage()).isEqualTo(Usage.NONE);
    }
}
