package com.jyoka.modelmesh.budget;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import java.util.Map;
import org.junit.jupiter.api.Test;

class UsageControllerTest {

    private final BudgetService budget = new BudgetService(new InMemoryBudgetStore(), 86_400, 2.0, Map.of(),
            new Metrics(), System::currentTimeMillis);
    private final UsageController controller = new UsageController(budget);

    @Test
    void aTenantSeesItsOwnSpendOnly() {
        budget.charge("acme", 0.25);
        budget.charge("globex", 1.5);

        Map<String, Object> acme = controller.usage(new Caller("acme", Role.USER));

        assertThat(acme.get("tenant")).isEqualTo("acme");
        assertThat(acme.get("spentUsd")).isEqualTo(0.25);
        assertThat(acme.get("limitUsd")).isEqualTo(2.0);
        assertThat(acme.get("remainingUsd")).isEqualTo(1.75);
    }

    @Test
    void withoutAuthenticationThereIsNoTenantAndNothingIsCounted() {
        Map<String, Object> m = controller.usage(null);

        assertThat(m.get("tenant")).isNull();
        assertThat(m.get("spentUsd")).isEqualTo(0.0);
    }
}
