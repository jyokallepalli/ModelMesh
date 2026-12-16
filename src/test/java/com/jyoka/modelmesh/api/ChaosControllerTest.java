package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ChaosControllerTest {

    private final MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final MockProvider b = new MockProvider("mock-b", 0, 0.0, 0.5);

    private ChaosController controller(ResilientCaller caller) {
        Router router = new Router(List.of(a, b), "round-robin");
        return new ChaosController(router, new Gateway(router, caller, new CircuitBreakers(5, 1000)));
    }

    @Test
    void setsASlowTailOnAMockProvider() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Map<String, Object> result = controller(caller).slow("mock-a", 0.05, 800);

            assertThat(a.slowRate()).isEqualTo(0.05);
            assertThat(a.slowMs()).isEqualTo(800);
            assertThat(b.slowRate()).isZero();
            assertThat(result.get("provider")).isEqualTo("mock-a");
        }
    }

    @Test
    void rejectsBadInput() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChaosController chaos = controller(caller);

            assertThatThrownBy(() -> chaos.slow("nope", 0.1, 100)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> chaos.slow("mock-a", 1.5, 100)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> chaos.hedge(-1)).isInstanceOf(ResponseStatusException.class);
        }
    }

    @Test
    void setsTheHedgeDelay() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Map<String, Object> result = controller(caller).hedge(150);

            assertThat(result.get("hedgeDelayMs")).isEqualTo(150L);
        }
    }
}
