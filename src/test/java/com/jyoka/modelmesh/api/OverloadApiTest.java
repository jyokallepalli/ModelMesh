package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderBusyException;
import com.jyoka.modelmesh.resilience.AdaptiveLimiter;
import com.jyoka.modelmesh.resilience.AdaptiveLimits;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

/** What a client sees when the gateway sheds load, the admin view of the limits, and the capacity control. */
class OverloadApiTest {

    @Test
    void sheddingIsA503WithRetryAfterAndItsOwnErrorCode() {
        ApiExceptionHandler.Rendered rendered = ApiExceptionHandler.describe(new ProviderBusyException("full"));

        assertThat(rendered.status()).isEqualTo(503);
        assertThat(rendered.code()).isEqualTo("overloaded");
        assertThat(rendered.retryAfterSeconds()).isEqualTo(1);

        ResponseEntity<Map<String, Object>> response = new ApiExceptionHandler().overloaded(new ProviderBusyException("full"));
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(response.getBody().get("error")).isEqualTo("overloaded");
    }

    @Test
    void anOpenCircuitIsStillThePlainUnavailableWithNoRetryAfter() {
        ApiExceptionHandler.Rendered rendered =
                ApiExceptionHandler.describe(new com.jyoka.modelmesh.provider.CircuitOpenException("open"));

        assertThat(rendered.code()).isEqualTo("unavailable");
        assertThat(rendered.retryAfterSeconds()).isZero();
    }

    @Test
    void theAdminViewShowsTheAdaptiveLimitAndHowMuchWasShed() throws Exception {
        MockProvider a = new MockProvider("mock-a", 200, 0.0, 1.0);
        AdaptiveLimits limits = new AdaptiveLimits(true, new AdaptiveLimiter.Config(1, 1, 1, 1.5, 0.9, 10_000));
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            Router router = new Router(List.of(a), "round-robin");
            Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), new Metrics(), 0, 0, 0, limits);
            PolicyController controller = new PolicyController(router, new CircuitBreakers(5, 60_000), gateway);
            Thread t = new Thread(() -> gateway.route(new ChatRequest("one", "c"),
                    com.jyoka.modelmesh.routing.RouteOptions.of(null)));
            t.start();
            Thread.sleep(60);
            assertThatThrownBy(() -> gateway.route(new ChatRequest("two", "c"),
                    com.jyoka.modelmesh.routing.RouteOptions.of(null))).isInstanceOf(ProviderBusyException.class);
            t.join();

            Map<?, ?> entry = (Map<?, ?>) ((List<?>) controller.providers().get("providers")).get(0);

            assertThat(entry.get("adaptiveLimit")).isEqualTo(1.0);
            assertThat(entry.get("shed")).isEqualTo(1L);
            assertThat(entry.get("baselineMs")).isNotNull();
            gateway.close();
        }
    }

    @Test
    void withAdaptiveLimitsOffTheAdminViewSaysSoWithNulls() {
        MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Router router = new Router(List.of(a), "round-robin");
            Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000));
            PolicyController controller = new PolicyController(router, new CircuitBreakers(5, 60_000), gateway);

            Map<?, ?> entry = (Map<?, ?>) ((List<?>) controller.providers().get("providers")).get(0);

            assertThat(entry.containsKey("adaptiveLimit")).isTrue();
            assertThat(entry.get("adaptiveLimit")).isNull();
            assertThat(entry.get("shed")).isNull();
        }
    }

    @Test
    void theCapacityControlSetsAndValidates() {
        MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Router router = new Router(List.of(a), "round-robin");
            ChaosController controller = new ChaosController(router, new Gateway(router, caller, new CircuitBreakers(5, 1000)));

            Map<String, Object> out = controller.capacity("mock-a", 6);

            assertThat(a.capacity()).isEqualTo(6);
            assertThat(out.get("capacity")).isEqualTo(6);
            assertThatThrownBy(() -> controller.capacity("mock-a", -1)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.capacity("nope", 3)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
