package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderBusyException;
import com.jyoka.modelmesh.resilience.AdaptiveLimiter;
import com.jyoka.modelmesh.resilience.AdaptiveLimits;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Adaptive concurrency limits seen through the gateway: shedding, learning and not leaking slots. */
class GatewayAdaptiveTest {

    private final Metrics metrics = new Metrics();

    private static ChatRequest ask(int i) {
        return new ChatRequest("adaptive prompt " + i, "c");
    }

    private Gateway gateway(ResilientCaller caller, AdaptiveLimits limits, MockProvider... providers) {
        return new Gateway(new Router(List.of(providers), "round-robin"), caller, new CircuitBreakers(1000, 60_000),
                metrics, 0, 0, 0, limits);
    }

    private static AdaptiveLimits fixed(int limit) {
        return new AdaptiveLimits(true, new AdaptiveLimiter.Config(limit, limit, limit, 1.5, 0.9, 10_000));
    }

    @Test
    void withoutAdaptiveLimitsNothingIsEverShed() throws Exception {
        MockProvider p = new MockProvider("only", 100, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, AdaptiveLimits.disabled(), p)) {
            AtomicInteger ok = new AtomicInteger();
            run(30, i -> {
                gateway.route(ask(i), RouteOptions.of(null));
                ok.incrementAndGet();
            });

            assertThat(ok.get()).isEqualTo(30);
            assertThat(gateway.adaptiveLimit("only")).isEqualTo(-1.0);
            assertThat(gateway.adaptiveLimiter("only")).isNull();
        }
    }

    @Test
    void callsBeyondTheLimitAreRefusedAtOnceAndTheRestSucceed() throws Exception {
        MockProvider p = new MockProvider("only", 300, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, fixed(3), p)) {
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger shed = new AtomicInteger();
            AtomicLong slowestRefusalMs = new AtomicLong();
            run(12, i -> {
                long start = System.nanoTime();
                try {
                    gateway.route(ask(i), RouteOptions.of(null));
                    ok.incrementAndGet();
                } catch (CircuitOpenException e) {
                    assertThat(e).isInstanceOf(ProviderBusyException.class);
                    assertThat(e.getMessage()).contains("shedding load").contains("3 concurrent calls");
                    shed.incrementAndGet();
                    slowestRefusalMs.accumulateAndGet((System.nanoTime() - start) / 1_000_000, Math::max);
                }
            });

            assertThat(ok.get()).isEqualTo(3);
            assertThat(shed.get()).isEqualTo(9);
            assertThat(slowestRefusalMs.get()).as("a refusal must not wait for the provider").isLessThan(150);
            assertThat(metrics.providerCallCounts().get("only")).containsEntry("shed", 9L);
            assertThat(gateway.adaptiveLimiter("only").rejected()).isEqualTo(9);
        }
    }

    @Test
    void shedLoadFailsOverToAProviderThatHasRoom() throws Exception {
        MockProvider small = new MockProvider("a-small", 300, 0.0, 1.0);
        MockProvider other = new MockProvider("b-other", 0, 0.0, 1.0);
        // only "a-small" is slow; both get a limit of 1, but "b-other" answers instantly so it is never full
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, fixed(1), small, other)) {
            RouteOptions toSmallFirst = RouteOptions.of("cost");
            small.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(
                    java.util.Set.of("chat"), 0, 0.0, 0.0, 0, java.util.Set.of(), 0));
            other.setProfile(new com.jyoka.modelmesh.provider.ProviderProfile(
                    java.util.Set.of("chat"), 0, 0.0, 0.0, 1, java.util.Set.of(), 0));
            CompletableHolder first = new CompletableHolder();
            Thread t = new Thread(() -> first.result = gateway.route(ask(1), toSmallFirst));
            t.start();
            Thread.sleep(100);

            GatewayResult second = gateway.route(ask(2), toSmallFirst);

            assertThat(second.provider()).isEqualTo("b-other");
            assertThat(second.failovers()).isEqualTo(1);
            t.join();
            assertThat(first.result.provider()).isEqualTo("a-small");
        }
    }

    private static final class CompletableHolder {
        volatile GatewayResult result;
    }

    @Test
    void slotsAreGivenBackAfterSuccessFailureAndTimeout() throws Exception {
        MockProvider ok = new MockProvider("ok", 10, 0.0, 1.0);
        MockProvider failing = new MockProvider("failing", 10, 1.0, 1.0);
        MockProvider hanging = new MockProvider("hanging", 400, 0.0, 1.0);
        AdaptiveLimits limits = new AdaptiveLimits(true, new AdaptiveLimiter.Config(5, 1, 50, 1.5, 0.9, 10_000));
        try (ResilientCaller caller = new ResilientCaller(100, 1, 1, 10)) {
            Gateway g1 = gateway(caller, limits, ok);
            Gateway g2 = gateway(caller, limits, failing);
            Gateway g3 = gateway(caller, limits, hanging);

            for (int i = 0; i < 6; i++) {
                g1.route(ask(i), RouteOptions.of(null));
                try {
                    g2.route(ask(i), RouteOptions.of(null));
                } catch (RuntimeException expected) {
                    // the provider fails every time
                }
                try {
                    g3.route(ask(i), RouteOptions.of(null));
                } catch (RuntimeException expected) {
                    // the provider times out every time
                }
            }

            assertThat(limits.forProvider("ok").inFlight()).isZero();
            assertThat(limits.forProvider("failing").inFlight()).isZero();
            assertThat(limits.forProvider("hanging").inFlight()).isZero();
            assertThat(g1.inFlight("ok")).isZero();
            g1.close();
            g2.close();
            g3.close();
        }
    }

    @Test
    void aTimeoutLowersTheLimitButAnOrdinaryFailureDoesNot() {
        MockProvider hanging = new MockProvider("hanging", 400, 0.0, 1.0);
        MockProvider failing = new MockProvider("failing", 5, 1.0, 1.0);
        AdaptiveLimits limits = new AdaptiveLimits(true, new AdaptiveLimiter.Config(20, 2, 50, 1.5, 0.9, 10_000));
        try (ResilientCaller caller = new ResilientCaller(100, 1, 1, 10);
             Gateway gateway = gateway(caller, limits, hanging, failing)) {
            RouteOptions onlyFailing = RouteOptions.of(null);
            for (int i = 0; i < 2; i++) {
                try {
                    gateway.route(ask(i), onlyFailing);
                } catch (RuntimeException expected) {
                    // both providers fail or time out
                }
            }

            assertThat(limits.forProvider("hanging").limit()).isLessThan(20.0);
            assertThat(limits.forProvider("failing").limit()).isEqualTo(20.0);
        }
    }

    @Test
    void streamsTakeASlotAndGiveItBack() throws Exception {
        MockProvider p = new MockProvider("only", 0, 0.0, 1.0);
        p.setChunkDelayMs(100);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10);
             Gateway gateway = gateway(caller, fixed(1), p)) {
            RecordingSink sink = new RecordingSink();
            Thread t = new Thread(() -> gateway.routeStream(ask(1), RouteOptions.of(null), sink));
            t.start();
            Thread.sleep(60);

            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> gateway.routeStream(ask(2), RouteOptions.of(null), new RecordingSink()))
                    .isInstanceOf(ProviderBusyException.class);

            t.join();
            assertThat(gateway.adaptiveLimiter("only").inFlight()).isZero();
            assertThat(gateway.adaptiveLimiter("only").limit()).isEqualTo(1.0);
        }
    }

    /**
     * The real point of the feature. The provider has a capacity of 4: more than 4 calls at once and everything
     * slows down in proportion. 40 workers hammer it. With a limit that learns, the gateway should settle near
     * the capacity, refuse the excess, and keep the calls it does accept fast.
     */
    @Test
    void underOverloadTheLimitSettlesNearTheProvidersCapacityAndAcceptedCallsStayFast() throws Exception {
        MockProvider p = new MockProvider("only", 40, 0.0, 1.0);
        p.setCapacity(4);
        AdaptiveLimits limits = new AdaptiveLimits(true, new AdaptiveLimiter.Config(60, 2, 200, 1.5, 0.9, 10_000));
        try (ResilientCaller caller = new ResilientCaller(5000, 1, 1, 10);
             Gateway gateway = gateway(caller, limits, p)) {
            for (int i = 0; i < 6; i++) {
                gateway.route(ask(i), RouteOptions.of(null)); // learn what a call costs when nothing is queueing
            }
            long end = System.nanoTime() + 3_000_000_000L;
            List<Long> accepted = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicInteger shed = new AtomicInteger();
            List<Thread> workers = new ArrayList<>();
            for (int w = 0; w < 40; w++) {
                final int id = w;
                Thread t = new Thread(() -> {
                    int n = 0;
                    while (System.nanoTime() < end) {
                        long start = System.nanoTime();
                        try {
                            gateway.route(ask(id * 100000 + n++), RouteOptions.of(null));
                            accepted.add((System.nanoTime() - start) / 1_000_000);
                        } catch (ProviderBusyException e) {
                            shed.incrementAndGet();
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException ie) {
                                return;
                            }
                        }
                    }
                });
                workers.add(t);
                t.start();
            }
            for (Thread t : workers) {
                t.join();
            }

            double limit = limits.forProvider("only").limit();
            List<Long> sorted = new ArrayList<>(accepted);
            java.util.Collections.sort(sorted);
            long median = sorted.get(sorted.size() / 2);
            assertThat(limit).as("limit after the run").isLessThan(25.0).isGreaterThanOrEqualTo(2.0);
            assertThat(shed.get()).as("excess requests refused").isGreaterThan(100);
            assertThat(median).as("median latency of accepted calls (ms); unprotected it would be ~400")
                    .isLessThan(150);
        }
    }

    private interface Job {
        void run(int i) throws Exception;
    }

    /** Runs n jobs at the same moment on n threads. */
    private static void run(int n, Job job) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < n; i++) {
            final int id = i;
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    job.run(id);
                } catch (Throwable e) {
                    errors.add(e);
                }
            });
            threads.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }
        if (!errors.isEmpty()) {
            throw new AssertionError("a worker failed", errors.get(0));
        }
    }
}
