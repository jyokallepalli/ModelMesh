package com.jyoka.modelmesh.budget;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/** What every budget store must do, in memory or in Redis. Tenant names are random so a shared Redis stays clean. */
abstract class BudgetStoreContract {

    abstract BudgetStore store();

    final String tenant = "t" + UUID.randomUUID().toString().replace("-", "");
    final long window = 20_000L;

    @Test
    void nothingSpentYetIsZero() {
        assertThat(store().spentMicros(tenant, window)).isZero();
    }

    @Test
    void addingReturnsTheNewTotalAndIsRemembered() {
        assertThat(store().addMicros(tenant, window, 150, 60_000)).isEqualTo(150);
        assertThat(store().addMicros(tenant, window, 50, 60_000)).isEqualTo(200);
        assertThat(store().spentMicros(tenant, window)).isEqualTo(200);
    }

    @Test
    void windowsAndTenantsAreSeparate() {
        store().addMicros(tenant, window, 100, 60_000);

        assertThat(store().spentMicros(tenant, window + 1)).isZero();
        assertThat(store().spentMicros(tenant + "x", window)).isZero();
    }

    @Test
    void manyThreadsAddingAtOnceLoseNothing() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 12; t++) {
            Thread thread = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < 200; i++) {
                    store().addMicros(tenant, window, 7, 60_000);
                }
            });
            threads.add(thread);
            thread.start();
        }
        go.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        assertThat(store().spentMicros(tenant, window)).isEqualTo(12L * 200 * 7);
    }
}
