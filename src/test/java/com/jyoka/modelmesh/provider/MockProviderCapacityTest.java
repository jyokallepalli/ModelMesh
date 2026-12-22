package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.api.ChatRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class MockProviderCapacityTest {

    /** Runs n calls at once and returns how long the slowest one took, in ms. */
    private static long slowestOf(MockProvider p, int n) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        AtomicLong slowest = new AtomicLong();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                long start = System.nanoTime();
                p.chat(new ChatRequest("x", "c"));
                slowest.accumulateAndGet((System.nanoTime() - start) / 1_000_000, Math::max);
            });
            threads.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }
        return slowest.get();
    }

    @Test
    void unlimitedByDefaultSoManyCallsAreAsFastAsOne() throws Exception {
        MockProvider p = new MockProvider("p", 60, 0.0, 1.0);

        assertThat(p.capacity()).isZero();
        assertThat(slowestOf(p, 20)).isLessThan(200);
    }

    @Test
    void beyondItsCapacityEveryCallSlowsDown() throws Exception {
        MockProvider p = new MockProvider("p", 60, 0.0, 1.0);
        p.setCapacity(2);

        long slowest = slowestOf(p, 10);   // 10 at once on a capacity of 2: about five times slower

        assertThat(slowest).isGreaterThan(200);
    }

    @Test
    void withinItsCapacityNothingSlowsDown() throws Exception {
        MockProvider p = new MockProvider("p", 60, 0.0, 1.0);
        p.setCapacity(10);

        assertThat(slowestOf(p, 8)).isLessThan(200);
    }

    @Test
    void negativeCapacityMeansUnlimited() {
        MockProvider p = new MockProvider("p", 0, 0.0, 1.0);
        p.setCapacity(-5);

        assertThat(p.capacity()).isZero();
    }
}
