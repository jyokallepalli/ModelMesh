package com.jyoka.modelmesh.budget;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class InMemoryBudgetStoreTest extends BudgetStoreContract {

    private final InMemoryBudgetStore store = new InMemoryBudgetStore();

    @Override
    BudgetStore store() {
        return store;
    }

    @Test
    void oldWindowsAreForgottenOnceANewOneStarts() {
        store.addMicros(tenant, 10, 100, 1000);
        store.addMicros(tenant, 11, 100, 1000);
        store.addMicros(tenant, 12, 100, 1000);

        assertThat(store.spentMicros(tenant, 10)).isZero();
        assertThat(store.spentMicros(tenant, 11)).isEqualTo(100);
        assertThat(store.spentMicros(tenant, 12)).isEqualTo(100);
    }
}
