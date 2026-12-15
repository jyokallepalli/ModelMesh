package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import org.junit.jupiter.api.Test;

class MockProviderTest {

    @Test
    void echoesPromptAndReportsName() {
        MockProvider provider = new MockProvider("mock-a", 0, 0.0);

        String text = provider.chat(new ChatRequest("hello", "client-1"));

        assertThat(provider.name()).isEqualTo("mock-a");
        assertThat(text).isEqualTo("[mock-a] echo: hello");
    }

    @Test
    void alwaysFailsWhenFailureRateIsOne() {
        MockProvider provider = new MockProvider("mock-a", 0, 1.0);

        assertThatThrownBy(() -> provider.chat(new ChatRequest("hello", null)))
                .isInstanceOf(ProviderException.class)
                .hasMessageContaining("mock-a");
    }

    @Test
    void neverFailsWhenFailureRateIsZero() {
        MockProvider provider = new MockProvider("mock-a", 0, 0.0);

        for (int i = 0; i < 200; i++) {
            assertThat(provider.chat(new ChatRequest("hi", null))).isNotNull();
        }
    }

    @Test
    void waitsAtLeastTheConfiguredLatency() {
        MockProvider provider = new MockProvider("mock-a", 40, 0.0);

        long start = System.nanoTime();
        provider.chat(new ChatRequest("hi", null));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(elapsedMs).isGreaterThanOrEqualTo(35);
    }
}
