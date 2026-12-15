package com.jyoka.modelmesh.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.Provider;
import java.util.List;
import org.junit.jupiter.api.Test;

class RouterTest {

    private final Provider a = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final Provider b = new MockProvider("mock-b", 0, 0.0, 0.5);

    @Test
    void roundRobinAlternatesProvidersInNameOrder() {
        Router router = new Router(List.of(b, a), "round-robin");

        assertThat(router.choose(null).name()).isEqualTo("mock-a");
        assertThat(router.choose(null).name()).isEqualTo("mock-b");
        assertThat(router.choose(null).name()).isEqualTo("mock-a");
        assertThat(router.choose(null).name()).isEqualTo("mock-b");
    }

    @Test
    void lowestCostPicksTheCheapestProvider() {
        Router router = new Router(List.of(a, b), "lowest-cost");

        for (int i = 0; i < 5; i++) {
            assertThat(router.choose(null).name()).isEqualTo("mock-b");
        }
    }

    @Test
    void lowestLatencyTriesEachProviderThenPicksTheFastest() {
        Router router = new Router(List.of(a, b), "lowest-latency");

        // nothing observed yet: first provider by name
        assertThat(router.choose(null).name()).isEqualTo("mock-a");
        router.recordLatency("mock-a", 200);

        // mock-b is unobserved (counts as 0 ms), so it gets a turn
        assertThat(router.choose(null).name()).isEqualTo("mock-b");
        router.recordLatency("mock-b", 50);

        // now b (50 ms) beats a (200 ms)
        assertThat(router.choose(null).name()).isEqualTo("mock-b");
    }

    @Test
    void ewmaSmoothsLatencyWithWeightPointTwo() {
        Router router = new Router(List.of(a, b), "round-robin");

        router.recordLatency("mock-a", 100);
        router.recordLatency("mock-a", 200);

        // 0.2 * 200 + 0.8 * 100
        assertThat(router.latencyEwma("mock-a")).isEqualTo(120.0);
    }

    @Test
    void routeByHeaderOverridesTheDefaultStrategy() {
        Router router = new Router(List.of(a, b), "round-robin");

        assertThat(router.choose("cost").name()).isEqualTo("mock-b");
        assertThat(router.choose("COST").name()).isEqualTo("mock-b");

        router.recordLatency("mock-a", 20);
        router.recordLatency("mock-b", 90);
        assertThat(router.choose("latency").name()).isEqualTo("mock-a");
    }

    @Test
    void unknownRouteByFallsBackToTheDefaultStrategy() {
        Router router = new Router(List.of(a, b), "lowest-cost");

        assertThat(router.choose("banana").name()).isEqualTo("mock-b");
    }

    @Test
    void unknownStrategyNameFallsBackToRoundRobin() {
        Router router = new Router(List.of(a, b), "nonsense");

        assertThat(router.choose(null).name()).isEqualTo("mock-a");
        assertThat(router.choose(null).name()).isEqualTo("mock-b");
    }

    @Test
    void rejectsAnEmptyProviderList() {
        assertThatThrownBy(() -> new Router(List.of(), "round-robin"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
