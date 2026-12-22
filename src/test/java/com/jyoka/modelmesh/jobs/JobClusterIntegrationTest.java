package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.idempotency.InMemoryIdempotencyStore;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.redis.RedisClient;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.tracing.Tracer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Two gateway instances sharing one Redis queue: every job runs once, and a dead instance's jobs are taken over. */
class JobClusterIntegrationTest {

    private static final class Instance implements AutoCloseable {
        final RedisClient redis = new RedisClient("localhost", 6379, 300, 1000, 8);
        final ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10);
        final Metrics metrics = new Metrics();
        final RedisJobBackend backend;
        final JobService jobs;
        final JobWorkers workers;

        Instance(String namespace, long leaseMs) {
            backend = new RedisJobBackend(redis, 60_000, System::currentTimeMillis, namespace);
            Router router = new Router(List.of(new MockProvider("only", 0, 0.0, 1.0)), "round-robin");
            Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
            ChatService chat = new ChatService(new RateLimiter(100_000, 100_000), new ResponseCache(10, 1000), gateway,
                    metrics);
            jobs = new JobService(backend, chat,
                    new IdempotencyService(new InMemoryIdempotencyStore(100), 60_000, 5_000, metrics), 10_000);
            workers = new JobWorkers(backend, chat, metrics, Tracer.noop(), 3, leaseMs, 3, 5, 100);
        }

        @Override
        public void close() {
            workers.stop();
            caller.close();
            redis.close();
        }
    }

    private static boolean redisUp() {
        try (RedisClient r = new RedisClient("localhost", 6379, 300, 1000, 1)) {
            return r.ping();
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Test
    void jobsSubmittedToOneInstanceAreSharedAndRunExactlyOnceAcrossBoth() throws Exception {
        assumeTrue(redisUp(), "no Redis on localhost:6379, skipping");
        String ns = "mmtest:" + UUID.randomUUID() + ":";
        try (Instance a = new Instance(ns, 60_000); Instance b = new Instance(ns, 60_000)) {
            a.workers.start();
            b.workers.start();
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                Instance submitter = i % 2 == 0 ? a : b;
                ids.add(submitter.jobs.submit(new JobRequest("job " + i, "c", null, null, null, null, false), "acme",
                        null).id());
            }
            long end = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < end
                    && ids.stream().anyMatch(id -> !a.jobs.get("acme", id).status().finished())) {
                Thread.sleep(20);
            }

            for (String id : ids) {
                Job j = b.jobs.get("acme", id); // read on the other instance than the one that took it
                assertThat(j.status()).as(id).isEqualTo(JobStatus.SUCCEEDED);
                assertThat(j.attempts()).as(id).isEqualTo(1);
            }
            assertThat(a.backend.queued()).isZero();
            assertThat(a.backend.running()).isZero();
            cleanup(a.redis, ns);
        }
    }

    @Test
    void whenAnInstanceDiesWithJobsInFlightTheOtherOneFinishesThem() throws Exception {
        assumeTrue(redisUp(), "no Redis on localhost:6379, skipping");
        String ns = "mmtest:" + UUID.randomUUID() + ":";
        try (Instance survivor = new Instance(ns, 300); Instance doomed = new Instance(ns, 300)) {
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                ids.add(doomed.jobs.submit(new JobRequest("orphan " + i, "c", null, null, null, null, false), "acme",
                        null).id());
            }
            // the doomed instance takes every job and then "crashes": no result, no more heartbeats
            for (int i = 0; i < 5; i++) {
                assertThat(doomed.backend.claim(300)).isPresent();
            }
            assertThat(survivor.backend.running()).isEqualTo(5);

            survivor.workers.start();
            long end = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < end
                    && ids.stream().anyMatch(id -> !survivor.jobs.get("acme", id).status().finished())) {
                Thread.sleep(25);
            }

            for (String id : ids) {
                Job j = survivor.jobs.get("acme", id);
                assertThat(j.status()).as(id).isEqualTo(JobStatus.SUCCEEDED);
                assertThat(j.attempts()).as(id).isEqualTo(2);
            }
            cleanup(survivor.redis, ns);
        }
    }

    private static void cleanup(RedisClient redis, String ns) {
        redis.command("EVAL", "for _, k in ipairs(redis.call('KEYS', ARGV[1])) do redis.call('DEL', k) end", "0",
                ns + "*");
    }
}
