package com.jyoka.modelmesh.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.metrics.Metrics;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class BudgetServiceTest {

    // 2026-12-22 12:00:00 UTC; the window is a UTC day, so it ends in 12 hours
    private final AtomicLong clock = new AtomicLong(1_797_940_800_000L);
    private final Metrics metrics = new Metrics();

    private BudgetService service(double defaultUsd, Map<String, Double> limits) {
        return new BudgetService(new InMemoryBudgetStore(), 86_400, defaultUsd, limits, metrics, clock::get);
    }

    private String prometheus() {
        StringBuilder sb = new StringBuilder();
        metrics.writePrometheus(sb);
        return sb.toString();
    }

    @Test
    void aDisabledServiceNeverRefusesAndNeverCounts() {
        BudgetService budget = BudgetService.disabled();

        budget.charge("acme", 1000);
        budget.check("acme");

        assertThat(budget.usage("acme").spentUsd()).isZero();
        assertThat(budget.enabled()).isFalse();
    }

    @Test
    void aTenantWithoutALimitIsNeverRefusedAndIsNotCounted() {
        BudgetService budget = service(0, Map.of("acme", 1.0));

        budget.charge("globex", 500);
        budget.check("globex");

        assertThat(budget.usage("globex").spentUsd()).isZero();
        assertThat(budget.usage("globex").enabled()).isFalse();
    }

    @Test
    void requestsAreAllowedUntilTheLimitIsReachedThenRefusedUntilTheWindowEnds() {
        BudgetService budget = service(1.0, Map.of());

        budget.check("acme");
        budget.charge("acme", 0.6);
        budget.check("acme");          // 0.6 of 1.0: still fine
        budget.charge("acme", 0.5);    // over by 0.1: the request that was running is not cut off

        assertThatThrownBy(() -> budget.check("acme")).isInstanceOfSatisfying(BudgetExceededException.class, e -> {
            assertThat(e.tenant()).isEqualTo("acme");
            assertThat(e.limitUsd()).isEqualTo(1.0);
            assertThat(e.spentUsd()).isEqualTo(1.1);
            assertThat(e.retryAfterSeconds()).isEqualTo(12 * 3600);
        });
        assertThat(prometheus()).contains("mesh_budget_rejected_total 1");
    }

    @Test
    void theBudgetStartsAgainInTheNextWindow() {
        BudgetService budget = service(1.0, Map.of());
        budget.charge("acme", 1.0);
        assertThatThrownBy(() -> budget.check("acme")).isInstanceOf(BudgetExceededException.class);

        clock.addAndGet(12 * 3600 * 1000L); // midnight UTC

        budget.check("acme");
        assertThat(budget.usage("acme").spentUsd()).isZero();
    }

    @Test
    void retryAfterCountsDownToTheEndOfTheWindow() {
        BudgetService budget = service(1.0, Map.of());
        budget.charge("acme", 1.0);
        clock.addAndGet(12 * 3600 * 1000L - 30_000); // 30 seconds before midnight

        assertThatThrownBy(() -> budget.check("acme")).isInstanceOfSatisfying(BudgetExceededException.class,
                e -> assertThat(e.retryAfterSeconds()).isEqualTo(30));
    }

    @Test
    void aTenantsOwnLimitWinsOverTheDefaultAndTenantsDoNotShareSpend() {
        BudgetService budget = service(1.0, Map.of("big", 100.0));

        budget.charge("big", 50);
        budget.charge("small", 1.0);

        budget.check("big");
        assertThatThrownBy(() -> budget.check("small")).isInstanceOf(BudgetExceededException.class);
        assertThat(budget.limitUsd("big")).isEqualTo(100.0);
        assertThat(budget.limitUsd("other")).isEqualTo(1.0);
    }

    @Test
    void noTenantMeansNoBudget() {
        BudgetService budget = service(0.000001, Map.of());

        budget.charge(null, 5);
        budget.check(null);
    }

    @Test
    void aFreeRequestIsNotCountedAndATinyOneCountsAtLeastOneMicroDollar() {
        BudgetService budget = service(1.0, Map.of());

        budget.charge("acme", 0);
        assertThat(budget.usage("acme").spentUsd()).isZero();

        budget.charge("acme", 0.0000001);
        assertThat(budget.usage("acme").spentUsd()).isEqualTo(0.000001);
    }

    @Test
    void manySmallChargesAddUpExactly() {
        BudgetService budget = service(1.0, Map.of());

        for (int i = 0; i < 1000; i++) {
            budget.charge("acme", 0.000132);
        }

        assertThat(budget.usage("acme").spentUsd()).isEqualTo(0.132);
    }

    @Test
    void ifTheStoreFailsRequestsAreLetThroughAndTheFailureIsCounted() {
        AtomicBoolean down = new AtomicBoolean(true);
        BudgetStore flaky = new BudgetStore() {
            @Override
            public long spentMicros(String tenant, long window) {
                if (down.get()) {
                    throw new IllegalStateException("redis is down");
                }
                return 0;
            }

            @Override
            public long addMicros(String tenant, long window, long micros, long ttlMs) {
                throw new IllegalStateException("redis is down");
            }
        };
        BudgetService budget = new BudgetService(flaky, 86_400, 1.0, Map.of(), metrics, clock::get);

        budget.check("acme");
        budget.charge("acme", 0.5);
        double spent = budget.usage("acme").spentUsd();

        assertThat(spent).isZero();
        assertThat(prometheus()).contains("mesh_budget_store_errors_total 3");
    }

    @Test
    void usageShowsTheWindowAndWhatIsLeft() {
        BudgetService budget = service(2.0, Map.of());
        budget.charge("acme", 0.5);

        BudgetService.Usage usage = budget.usage("acme");
        Map<String, Object> m = usage.toMap();

        assertThat(usage.remainingUsd()).isEqualTo(1.5);
        assertThat(m.get("tenant")).isEqualTo("acme");
        assertThat(m.get("budgetEnabled")).isEqualTo(true);
        assertThat(m.get("spentUsd")).isEqualTo(0.5);
        assertThat(m.get("limitUsd")).isEqualTo(2.0);
        assertThat(m.get("remainingUsd")).isEqualTo(1.5);
        assertThat(m.get("windowStart")).isEqualTo("2026-12-22T00:00:00Z");
        assertThat(m.get("windowEnd")).isEqualTo("2026-12-23T00:00:00Z");
    }

    @Test
    void usageOfATenantWithoutALimitHasNoLimitFields() {
        Map<String, Object> m = service(0, Map.of()).usage("acme").toMap();

        assertThat(m.get("budgetEnabled")).isEqualTo(false);
        assertThat(m.containsKey("limitUsd")).isFalse();
        assertThat(m.containsKey("remainingUsd")).isFalse();
    }

    @Test
    void theTenantListIsReadFromTheSetting() {
        assertThat(BudgetService.parseLimits("acme:5.0, ops : 20 ,")).isEqualTo(Map.of("acme", 5.0, "ops", 20.0));
        assertThat(BudgetService.parseLimits("")).isEmpty();
        assertThat(BudgetService.parseLimits(null)).isEmpty();
    }

    @Test
    void aMistakeInTheTenantListStopsTheStartWithAMessageThatNamesIt() {
        assertThatThrownBy(() -> BudgetService.parseLimits("acme")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("acme").hasMessageContaining("tenant:usd");
        assertThatThrownBy(() -> BudgetService.parseLimits("acme:lots")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("acme:lots");
        assertThatThrownBy(() -> BudgetService.parseLimits("acme:-1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BudgetService.parseLimits(":5")).isInstanceOf(IllegalArgumentException.class);
    }
}
