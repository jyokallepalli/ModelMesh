package com.jyoka.modelmesh.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ExperimentControllerTest {

    private final Experiments experiments = new Experiments(
            new Router(List.of(new MockProvider("a", 0, 0.0, 1.0), new MockProvider("b", 0, 0.0, 1.0)), "round-robin"),
            new Metrics());
    private final ExperimentController controller = new ExperimentController(experiments);

    @AfterEach
    void close() {
        experiments.close();
    }

    @Test
    void showsWhatIsOnAndWhatIsOff() {
        controller.canary("b", 5);

        Map<String, Object> m = controller.show();

        @SuppressWarnings("unchecked")
        Map<String, Object> canary = (Map<String, Object>) m.get("canary");
        @SuppressWarnings("unchecked")
        Map<String, Object> shadow = (Map<String, Object>) m.get("shadow");
        assertThat(canary.get("active")).isEqualTo(true);
        assertThat(canary.get("provider")).isEqualTo("b");
        assertThat(canary.get("percent")).isEqualTo(5.0);
        assertThat(shadow.get("active")).isEqualTo(false);
        assertThat(shadow.containsKey("provider")).isFalse();
    }

    @Test
    void percentZeroTurnsAnExperimentOff() {
        controller.shadow("a", 30);
        controller.shadow("a", 0);

        assertThat(experiments.shadow().active()).isFalse();
    }

    @Test
    void badInputIsA400() {
        assertThatThrownBy(() -> controller.canary("nobody", 5)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("nobody");
        assertThatThrownBy(() -> controller.shadow("a", 150)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("between 0 and 100");
    }
}
