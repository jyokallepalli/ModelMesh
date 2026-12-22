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

class ChaosStreamControllerTest {

    private final MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final MockProvider b = new MockProvider("mock-b", 0, 0.0, 0.5);

    private ChaosController controller(ResilientCaller caller) {
        Router router = new Router(List.of(a, b), "round-robin");
        return new ChaosController(router, new Gateway(router, caller, new CircuitBreakers(5, 1000)));
    }

    @Test
    void setsStreamCutAndChunkDelayOnAMockProvider() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Map<String, Object> result = controller(caller).stream("mock-a", 3, 40);

            assertThat(a.cutStreamAfter()).isEqualTo(3);
            assertThat(a.chunkDelayMs()).isEqualTo(40L);
            assertThat(b.cutStreamAfter()).isEqualTo(-1);
            assertThat(result.get("cutAfter")).isEqualTo(3);
        }
    }

    @Test
    void rejectsAnUnknownProviderAndANegativeDelay() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChaosController chaos = controller(caller);

            assertThatThrownBy(() -> chaos.stream("nope", -1, 15)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> chaos.stream("mock-a", -1, -5)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
