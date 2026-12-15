package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class AdminControllerTest {

    private final MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final MockProvider b = new MockProvider("mock-b", 0, 0.0, 0.5);
    private final CircuitBreakers breakers = new CircuitBreakers(3, 1000);
    private final AdminController admin =
            new AdminController(new Router(List.of(a, b), "round-robin"), breakers);

    @Test
    void setsTheFailureRateOfAMockProvider() {
        AdminController.ProviderStatus status = admin.setFailureRate("mock-a", 1.0);

        assertThat(a.failureRate()).isEqualTo(1.0);
        assertThat(b.failureRate()).isEqualTo(0.0);
        assertThat(status.provider()).isEqualTo("mock-a");
        assertThat(status.mockFailureRate()).isEqualTo(1.0);
    }

    @Test
    void rejectsAnUnknownProvider() {
        assertThatThrownBy(() -> admin.setFailureRate("nope", 1.0))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void rejectsAValueOutsideZeroToOne() {
        assertThatThrownBy(() -> admin.setFailureRate("mock-a", 1.5))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> admin.setFailureRate("mock-a", -0.1))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void statusListsEveryProviderWithItsCircuitState() {
        List<AdminController.ProviderStatus> status = admin.status();

        assertThat(status).extracting(AdminController.ProviderStatus::provider)
                .containsExactly("mock-a", "mock-b");
        assertThat(status).extracting(AdminController.ProviderStatus::circuit)
                .containsOnly("CLOSED");
    }
}
