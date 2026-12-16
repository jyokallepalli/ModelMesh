package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.api.ChatRequest;
import org.junit.jupiter.api.Test;

class MockProviderSlowTailTest {

    private static long timeOf(MockProvider provider) {
        long start = System.nanoTime();
        provider.chat(new ChatRequest("hi", null));
        return (System.nanoTime() - start) / 1_000_000;
    }

    @Test
    void aSlowRateOfOneAlwaysUsesTheSlowLatency() {
        MockProvider provider = new MockProvider("p", 1, 0.0);
        provider.setSlowTail(1.0, 120);

        assertThat(timeOf(provider)).isGreaterThanOrEqualTo(120);
    }

    @Test
    void noSlowTailByDefault() {
        MockProvider provider = new MockProvider("p", 1, 0.0);

        assertThat(provider.slowRate()).isZero();
        assertThat(timeOf(provider)).isLessThan(100);
    }

    @Test
    void theSlowTailCanBeSwitchedOff() {
        MockProvider provider = new MockProvider("p", 1, 0.0);
        provider.setSlowTail(1.0, 500);
        provider.setSlowTail(0.0, 0);

        assertThat(timeOf(provider)).isLessThan(200);
    }
}
