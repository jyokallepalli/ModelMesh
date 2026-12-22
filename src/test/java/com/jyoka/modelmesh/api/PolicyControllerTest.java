package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class PolicyControllerTest {

    private final MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final MockProvider b = new MockProvider("mock-b", 0, 0.0, 0.5);

    PolicyControllerTest() {
        a.setProfile(new ProviderProfile(Set.of("chat", "reasoning"), 4000, 3.0, 15.0, 0, Set.of(), 0));
        b.setProfile(new ProviderProfile(Set.of("chat"), 0, 0.5, 2.5, 1, Set.of("acme"), 4));
    }

    @Test
    void listsEveryProviderWithItsPolicyAndItsState() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Router router = new Router(List.of(a, b), "round-robin", 300);
            PolicyController controller = new PolicyController(router, new CircuitBreakers(5, 60_000),
                    new Gateway(router, caller, new CircuitBreakers(5, 60_000), new Metrics()));

            Map<String, Object> out = controller.providers();

            assertThat(out.get("assumedOutputTokens")).isEqualTo(300);
            List<?> providers = (List<?>) out.get("providers");
            assertThat(providers).hasSize(2);
            Map<?, ?> first = (Map<?, ?>) providers.get(0);
            assertThat(first.get("name")).isEqualTo("mock-a");
            assertThat(first.get("enabled")).isEqualTo(true);
            assertThat(first.get("circuit")).isEqualTo("CLOSED");
            assertThat(first.get("inFlight")).isEqualTo(0);
            assertThat(first.get("maxInputTokens")).isEqualTo(4000);
            assertThat(first.get("inputUsdPerMtok")).isEqualTo(3.0);
            Map<?, ?> second = (Map<?, ?>) providers.get(1);
            assertThat(second.get("priority")).isEqualTo(1);
            assertThat(second.get("maxConcurrent")).isEqualTo(4);
            assertThat(second.get("tenants")).isEqualTo(Set.of("acme"));
        }
    }

    @Test
    void aProviderCanBeSwitchedOffAndOnAndRoutingFollows() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Router router = new Router(List.of(a, b), "round-robin");
            PolicyController controller = new PolicyController(router, new CircuitBreakers(5, 60_000),
                    new Gateway(router, caller, new CircuitBreakers(5, 60_000), new Metrics()));

            Map<String, Object> off = controller.setEnabled("mock-a", false);

            assertThat(off.get("enabled")).isEqualTo(false);
            assertThat(router.candidates(RouteOptions.of(null).withTenant("acme"), 10).get(0).name()).isEqualTo("mock-b");
            Map<?, ?> listed = (Map<?, ?>) ((List<?>) controller.providers().get("providers")).get(0);
            assertThat(listed.get("enabled")).isEqualTo(false);

            controller.setEnabled("mock-a", true);
            assertThat(router.isEnabled("mock-a")).isTrue();
        }
    }

    @Test
    void anUnknownProviderIsA404() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Router router = new Router(List.of(a, b), "round-robin");
            PolicyController controller = new PolicyController(router, new CircuitBreakers(5, 60_000),
                    new Gateway(router, caller, new CircuitBreakers(5, 60_000), new Metrics()));

            assertThatThrownBy(() -> controller.setEnabled("nope", false)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
