package com.jyoka.modelmesh.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.routing.InvalidRequestException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class IdempotencyServiceTest {

    private final Metrics metrics = new Metrics();
    private final IdempotencyService service = new IdempotencyService(new InMemoryIdempotencyStore(100), 60_000,
            5_000, metrics);

    private String prometheus() {
        StringBuilder sb = new StringBuilder();
        metrics.writePrometheus(sb);
        return sb.toString();
    }

    @Test
    void theWorkRunsOnceAndARepeatGetsTheSameAnswerMarkedAsReplay() {
        AtomicInteger runs = new AtomicInteger();

        IdempotencyService.Result first = service.run("acme", "k1", "fp", () -> "answer-" + runs.incrementAndGet());
        IdempotencyService.Result second = service.run("acme", "k1", "fp", () -> "answer-" + runs.incrementAndGet());

        assertThat(first.body()).isEqualTo("answer-1");
        assertThat(first.replay()).isFalse();
        assertThat(second.body()).isEqualTo("answer-1");
        assertThat(second.replay()).isTrue();
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void aFailedRunFreesTheKeySoTheRetryRunsAgain() {
        AtomicInteger runs = new AtomicInteger();
        assertThatThrownBy(() -> service.run("acme", "k1", "fp", () -> {
            runs.incrementAndGet();
            throw new IllegalStateException("provider down");
        })).isInstanceOf(IllegalStateException.class);

        IdempotencyService.Result retry = service.run("acme", "k1", "fp", () -> "ok-" + runs.incrementAndGet());

        assertThat(retry.body()).isEqualTo("ok-2");
        assertThat(retry.replay()).isFalse();
    }

    @Test
    void aDifferentRequestOnTheSameKeyIsRefused() {
        service.run("acme", "k1", "fp-1", () -> "a");

        assertThatThrownBy(() -> service.run("acme", "k1", "fp-2", () -> "b"))
                .isInstanceOf(IdempotencyMismatchException.class);
    }

    @Test
    void theSameKeyWhileTheFirstIsStillRunningIsAConflictAndRunsNothing() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        Thread first = new Thread(() -> service.run("acme", "k1", "fp", () -> {
            runs.incrementAndGet();
            started.countDown();
            try {
                finish.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "done";
        }));
        first.start();
        started.await();

        assertThatThrownBy(() -> service.run("acme", "k1", "fp", () -> {
            runs.incrementAndGet();
            return "second";
        })).isInstanceOf(IdempotencyInProgressException.class);

        finish.countDown();
        first.join();
        assertThat(runs.get()).isEqualTo(1);
        assertThat(service.run("acme", "k1", "fp", () -> "third").body()).isEqualTo("done");
    }

    @Test
    void manyConcurrentRepeatsRunTheWorkExactlyOnce() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        int callers = 30;
        CountDownLatch go = new CountDownLatch(1);
        List<String> bodies = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger conflicts = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    bodies.add(service.run("acme", "k1", "fp", () -> {
                        runs.incrementAndGet();
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "only";
                    }).body());
                } catch (IdempotencyInProgressException e) {
                    conflicts.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            threads.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }

        assertThat(runs.get()).isEqualTo(1);
        assertThat(bodies.size() + conflicts.get()).isEqualTo(callers);
        for (String b : bodies) {
            assertThat(b).isEqualTo("only");
        }
    }

    @Test
    void keysBelongToATenant() {
        service.run("acme", "same-key", "fp", () -> "acme-answer");

        IdempotencyService.Result other = service.run("globex", "same-key", "fp", () -> "globex-answer");

        assertThat(other.body()).isEqualTo("globex-answer");
        assertThat(other.replay()).isFalse();
        assertThat(service.run(null, "same-key", "fp", () -> "anon").body()).isEqualTo("anon");
    }

    @Test
    void badKeysAreRejectedBeforeAnythingRuns() {
        AtomicInteger runs = new AtomicInteger();
        String[] bad = {"", "has space", "semi;colon", "x".repeat(129), "new\nline", "caf\u00e9", "a/b"};
        for (String key : bad) {
            assertThatThrownBy(() -> service.run("acme", key, "fp", () -> "x" + runs.incrementAndGet()))
                    .as("key '%s'", key).isInstanceOf(InvalidRequestException.class);
        }
        assertThat(runs.get()).isZero();
        assertThat(IdempotencyService.validate("order-1234:retry.2_A")).isEqualTo("order-1234:retry.2_A");
        assertThat(IdempotencyService.validate("x".repeat(128))).hasSize(128);
    }

    @Test
    void ifTheStoreIsDownTheRequestStillRunsAndIsCounted() {
        IdempotencyStore broken = new IdempotencyStore() {
            @Override
            public Claim claim(String k, String fp, long ms) {
                throw new IllegalStateException("redis is down");
            }

            @Override
            public void complete(String k, String fp, String body, long ttl) {
                throw new IllegalStateException("redis is down");
            }

            @Override
            public void release(String k) {
                throw new IllegalStateException("redis is down");
            }
        };
        IdempotencyService unprotected = new IdempotencyService(broken, 60_000, 5_000, metrics);

        IdempotencyService.Result result = unprotected.run("acme", "k", "fp", () -> "still works");

        assertThat(result.body()).isEqualTo("still works");
        assertThat(result.replay()).isFalse();
        assertThat(prometheus()).contains("mesh_idempotent_requests_total{result=\"error\"} 1");
    }

    @Test
    void aStoreThatFailsAfterTheWorkDoesNotLoseTheAnswer() {
        IdempotencyStore flaky = new InMemoryIdempotencyStore(10) {
            @Override
            public synchronized void complete(String k, String fp, String body, long ttl) {
                throw new IllegalStateException("could not save");
            }
        };
        IdempotencyService svc = new IdempotencyService(flaky, 60_000, 5_000, metrics);

        assertThat(svc.run("acme", "k", "fp", () -> "answer").body()).isEqualTo("answer");
    }

    @Test
    void everyOutcomeIsCounted() {
        service.run("acme", "a", "fp", () -> "x");
        service.run("acme", "a", "fp", () -> "x");
        try {
            service.run("acme", "a", "other", () -> "x");
        } catch (IdempotencyMismatchException expected) {
            // counted as mismatch
        }

        String text = prometheus();
        assertThat(text).contains("mesh_idempotent_requests_total{result=\"new\"} 1");
        assertThat(text).contains("mesh_idempotent_requests_total{result=\"replay\"} 1");
        assertThat(text).contains("mesh_idempotent_requests_total{result=\"mismatch\"} 1");
    }
}
