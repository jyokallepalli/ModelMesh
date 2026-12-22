package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.idempotency.IdempotencyInProgressException;
import com.jyoka.modelmesh.idempotency.IdempotencyMismatchException;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.idempotency.InMemoryIdempotencyStore;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.InvalidRequestException;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.tracing.RecordingExporter;
import com.jyoka.modelmesh.tracing.Span;
import com.jyoka.modelmesh.tracing.Tracer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Submitting jobs and running them, driven step by step (no timing) except where a test says otherwise. */
class JobWorkersTest {

    private final AtomicLong clock = new AtomicLong(1_766_000_000_000L);
    private final Metrics metrics = new Metrics();
    private final AtomicInteger providerCalls = new AtomicInteger();
    private final InMemoryJobBackend backend = new InMemoryJobBackend(600_000, clock::get);
    private final RecordingExporter exporter = new RecordingExporter();
    private final Tracer tracer = Tracer.recording(exporter, 1.0);
    private ResilientCaller caller;

    @AfterEach
    void close() {
        if (caller != null) {
            caller.close();
        }
    }

    private MockProvider provider(String name, double failureRate) {
        MockProvider p = new MockProvider(name, 0, failureRate, 1.0) {
            @Override
            public String chat(ChatRequest request) {
                providerCalls.incrementAndGet();
                return super.chat(request);
            }
        };
        p.setProfile(new ProviderProfile(Set.of("chat"), 0, 1.0, 2.0, 0, Set.of(), 0));
        return p;
    }

    private static final class Fixture {
        JobService jobs;
        JobWorkers workers;
        ChatService chat;
    }

    private Fixture fixture(RateLimiter limiter, long maxQueued, int maxAttempts, MockProvider... providers) {
        caller = new ResilientCaller(1000, 1, 1, 10);
        Router router = new Router(List.of(providers), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(1000, 60_000), metrics, 0, 0, 0,
                com.jyoka.modelmesh.resilience.AdaptiveLimits.disabled(), tracer);
        Fixture f = new Fixture();
        f.chat = new ChatService(limiter, new ResponseCache(100, 60_000), gateway, metrics);
        IdempotencyService idempotency = new IdempotencyService(new InMemoryIdempotencyStore(100), 60_000, 5_000, metrics);
        f.jobs = new JobService(backend, f.chat, idempotency, maxQueued);
        f.workers = new JobWorkers(backend, f.chat, metrics, tracer, 1, 60_000, maxAttempts, 10, 50);
        return f;
    }

    private Fixture fixture(MockProvider... providers) {
        return fixture(new RateLimiter(1000, 1000), 100, 3, providers);
    }

    private static JobRequest request(String prompt) {
        return new JobRequest(prompt, "c", null, null, null, null, false);
    }

    private String prometheus() {
        StringBuilder sb = new StringBuilder();
        metrics.writePrometheus(sb);
        return sb.toString();
    }

    private void runNext(Fixture f) {
        f.workers.runJob(backend.claim(60_000).orElseThrow());
    }

    @Test
    void aJobRunsAndItsResultIsWhatChatWouldHaveAnswered() {
        Fixture f = fixture(provider("mock-a", 0.0));
        String id = f.jobs.submit(request("write a haiku"), "acme", null).id();
        assertThat(f.jobs.get("acme", id).status()).isEqualTo(JobStatus.QUEUED);

        runNext(f);

        Job done = f.jobs.get("acme", id);
        assertThat(done.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(done.attempts()).isEqualTo(1);
        Map<String, Object> view = JobService.view(done);
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) view.get("result");
        assertThat(result.get("text")).isEqualTo("[mock-a] echo: write a haiku");
        assertThat(result.get("provider")).isEqualTo("mock-a");
        assertThat(result.containsKey("usage")).isTrue();
        assertThat(view.get("status")).isEqualTo("succeeded");
        assertThat(view.containsKey("error")).isFalse();
        assertThat(prometheus()).contains("mesh_jobs_finished_total{outcome=\"succeeded\"} 1");
    }

    @Test
    void theRoutingHeadersTravelWithTheJob() {
        MockProvider plain = provider("a-plain", 0.0);
        MockProvider smart = provider("b-smart", 0.0);
        smart.setProfile(new ProviderProfile(Set.of("chat", "reasoning"), 0, 1.0, 2.0, 0, Set.of(), 0));
        Fixture f = fixture(plain, smart);
        String id = f.jobs.submit(new JobRequest("think", "c", null, "reasoning", null, null, false), "acme", null)
                .id();

        runNext(f);

        assertThat(JobService.view(f.jobs.get("acme", id)).toString()).contains("b-smart");
    }

    @Test
    void whenEveryProviderIsDownTheJobIsRetriedAndFinallyFailsLikeChatWould() {
        Fixture f = fixture(new RateLimiter(1000, 1000), 100, 3, provider("down", 1.0));
        String id = f.jobs.submit(request("never works"), "acme", null).id();

        runNext(f); // attempt 1: back to the queue
        assertThat(f.jobs.get("acme", id).status()).isEqualTo(JobStatus.QUEUED);
        runNext(f); // attempt 2: back to the queue
        assertThat(f.jobs.get("acme", id).status()).isEqualTo(JobStatus.QUEUED);
        runNext(f); // attempt 3: used up

        Job failed = f.jobs.get("acme", id);
        assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failed.attempts()).isEqualTo(3);
        assertThat(failed.errorCode()).isEqualTo("provider_error");
        assertThat(failed.errorStatus()).isEqualTo(502);
        Map<String, Object> view = JobService.view(failed);
        assertThat(view.get("status")).isEqualTo("failed");
        assertThat(view.containsKey("result")).isFalse();
        assertThat(prometheus()).contains("outcome=\"retried\"} 2").contains("outcome=\"failed\"} 1");
    }

    @Test
    void aRequestThatCanNeverWorkFailsAtOnceWithoutRetries() {
        Fixture f = fixture(provider("only", 0.0));
        String id = f.jobs.submit(new JobRequest("x", "c", null, "teleportation", null, null, false), "acme", null)
                .id();

        runNext(f);

        Job failed = f.jobs.get("acme", id);
        assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failed.attempts()).isEqualTo(1);
        assertThat(failed.errorCode()).isEqualTo("no_capable_provider");
        assertThat(failed.errorStatus()).isEqualTo(422);
        assertThat(providerCalls.get()).isZero();
    }

    @Test
    void theRateLimitIsChargedOnceWhenTheJobIsAcceptedNotAgainByTheWorker() {
        Fixture f = fixture(new RateLimiter(1, 0.0001), 100, 3, provider("only", 0.0));

        String id = f.jobs.submit(request("one token only"), "acme", null).id();
        assertThatThrownBy(() -> f.jobs.submit(request("second"), "acme", null))
                .isInstanceOf(RateLimitExceededException.class);
        runNext(f);

        assertThat(f.jobs.get("acme", id).status()).isEqualTo(JobStatus.SUCCEEDED);
    }

    @Test
    void aTenantCannotSeeAnotherTenantsJobAndItLooksLikeNoSuchJob() {
        Fixture f = fixture(provider("only", 0.0));
        String id = f.jobs.submit(request("private"), "acme", null).id();

        assertThatThrownBy(() -> f.jobs.get("globex", id)).isInstanceOf(JobNotFoundException.class);
        assertThatThrownBy(() -> f.jobs.get(null, id)).isInstanceOf(JobNotFoundException.class);
        assertThatThrownBy(() -> f.jobs.get("acme", "job_nope")).isInstanceOf(JobNotFoundException.class);
        assertThat(f.jobs.get("acme", id).id()).isEqualTo(id);
    }

    @Test
    void withoutAuthenticationJobsBelongToNobodyAndAreReadableWithoutATenant() {
        Fixture f = fixture(provider("only", 0.0));
        String id = f.jobs.submit(request("open"), null, null).id();

        assertThat(f.jobs.get(null, id).tenant()).isEmpty();
    }

    @Test
    void repeatingASubmitWithTheSameKeyReturnsTheSameJobAndQueuesNothingNew() {
        Fixture f = fixture(provider("only", 0.0));

        JobService.Submitted first = f.jobs.submit(request("retry safe"), "acme", "key-1");
        JobService.Submitted second = f.jobs.submit(request("retry safe"), "acme", "key-1");

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(first.replay()).isFalse();
        assertThat(second.replay()).isTrue();
        assertThat(backend.queued()).isEqualTo(1);
    }

    @Test
    void theSameKeyWithADifferentRequestIsRefused() {
        Fixture f = fixture(provider("only", 0.0));
        f.jobs.submit(request("first"), "acme", "key-1");

        assertThatThrownBy(() -> f.jobs.submit(request("second"), "acme", "key-1"))
                .isInstanceOf(IdempotencyMismatchException.class);
        assertThat(backend.queued()).isEqualTo(1);
    }

    @Test
    void aChatRequestAndAJobCannotShareAKey() {
        Fixture f = fixture(provider("only", 0.0));
        f.jobs.submit(request("same prompt"), "acme", "shared-key");

        // /v1/chat fingerprints with "chat", jobs with "job": the same key means two different requests
        IdempotencyService idem = new IdempotencyService(new InMemoryIdempotencyStore(10), 1000, 1000, metrics);
        idem.run("acme", "k", com.jyoka.modelmesh.idempotency.Fingerprint.of("chat", "p"), () -> "x");
        assertThatThrownBy(() -> idem.run("acme", "k", com.jyoka.modelmesh.idempotency.Fingerprint.of("job", "p"),
                () -> "y")).isInstanceOf(IdempotencyMismatchException.class);
    }

    @Test
    void aFullQueueRefusesNewJobsAndAFailedSubmitDoesNotBlockItsKey() {
        Fixture f = fixture(new RateLimiter(1000, 1000), 2, 3, provider("only", 0.0));
        f.jobs.submit(request("a"), "acme", null);
        f.jobs.submit(request("b"), "acme", null);

        assertThatThrownBy(() -> f.jobs.submit(request("c"), "acme", "key-c")).isInstanceOf(JobQueueFullException.class);
        runNext(f); // room again

        JobService.Submitted ok = f.jobs.submit(request("c"), "acme", "key-c");
        assertThat(ok.replay()).isFalse();
    }

    @Test
    void aBadHeaderIsRefusedAtSubmitNotDiscoveredByAWorker() {
        Fixture f = fixture(provider("only", 0.0));

        assertThatThrownBy(() -> f.jobs.submit(new JobRequest("x", "c", null, null, "free", null, false), "acme", null))
                .isInstanceOf(InvalidRequestException.class);
        assertThat(backend.queued()).isZero();
    }

    @Test
    void aJobWhoseWorkerDiedIsRecoveredAndFinishedByAnother() {
        Fixture f = fixture(provider("only", 0.0));
        String id = f.jobs.submit(request("survive a crash"), "acme", null).id();
        backend.claim(1_000); // a worker takes it and dies: no result, no heartbeat
        clock.addAndGet(5_000);

        assertThat(backend.recoverExpired(3)).isEqualTo(1);
        runNext(f);

        Job done = f.jobs.get("acme", id);
        assertThat(done.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(done.attempts()).isEqualTo(2);
    }

    @Test
    void aWorkerThatFinishesAfterItsJobWasGivenAwayIsCountedAsSupersededAndChangesNothing() {
        Fixture f = fixture(provider("only", 0.0));
        String id = f.jobs.submit(request("slow worker"), "acme", null).id();
        Job slow = backend.claim(1_000).orElseThrow();
        clock.addAndGet(5_000);
        backend.recoverExpired(3);
        Job fresh = backend.claim(60_000).orElseThrow();
        f.workers.runJob(fresh);

        f.workers.runJob(slow); // wakes up late

        assertThat(f.jobs.get("acme", id).attempts()).isEqualTo(2);
        assertThat(f.jobs.get("acme", id).status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(prometheus()).contains("outcome=\"superseded\"} 1");
    }

    @Test
    void theWorkJoinsTheTraceOfTheRequestThatSubmittedIt() {
        Fixture f = fixture(provider("only", 0.0));
        Span submitRequest = tracer.startServer("POST /v1/jobs", null);
        String id;
        try (Tracer.Scope ignored = tracer.open(submitRequest)) {
            id = f.jobs.submit(request("traced job"), "acme", null).id();
        }
        submitRequest.end();

        runNext(f);

        Span run = exporter.only("job.run");
        assertThat(run.traceId()).isEqualTo(submitRequest.traceId());
        assertThat(run.parentSpanId()).isEqualTo(submitRequest.spanId());
        assertThat(run.attributes().get("mesh.job_id")).isEqualTo(id);
        assertThat(run.attributes().get("mesh.job_attempt")).isEqualTo(1L);
        assertThat(exporter.only("gateway.route").parentSpanId()).isEqualTo(run.spanId());
    }

    @Test
    void realWorkerThreadsRunManyJobsExactlyOnceEach() throws Exception {
        Fixture f = fixture(new RateLimiter(10_000, 10_000), 1000, 3, provider("only", 0.0));
        JobWorkers workers = new JobWorkers(backend, f.chat, metrics, tracer, 4, 60_000, 3, 5, 50);
        workers.start();
        try {
            List<String> ids = new java.util.ArrayList<>();
            for (int i = 0; i < 40; i++) {
                ids.add(f.jobs.submit(request("job number " + i), "acme", null).id());
            }
            long end = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < end
                    && ids.stream().anyMatch(id -> !f.jobs.get("acme", id).status().finished())) {
                Thread.sleep(20);
            }

            for (String id : ids) {
                Job j = f.jobs.get("acme", id);
                assertThat(j.status()).as(id).isEqualTo(JobStatus.SUCCEEDED);
                assertThat(j.attempts()).as(id).isEqualTo(1);
            }
            assertThat(providerCalls.get()).isEqualTo(40);
            assertThat(backend.queued()).isZero();
            assertThat(backend.running()).isZero();
        } finally {
            workers.stop();
        }
    }

    @Test
    void stoppingTheWorkersStopsTheThreads() throws Exception {
        Fixture f = fixture(provider("only", 0.0));
        JobWorkers workers = new JobWorkers(backend, f.chat, metrics, tracer, 3, 60_000, 3, 5, 50);
        workers.start();
        Thread.sleep(50);

        workers.stop();
        Thread.sleep(50);

        boolean any = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().startsWith("job-worker-") && t.isAlive());
        assertThat(any).isFalse();
        String id = f.jobs.submit(request("after stop"), "acme", null).id();
        Thread.sleep(100);
        assertThat(f.jobs.get("acme", id).status()).isEqualTo(JobStatus.QUEUED);
    }

    @Test
    void queueDepthShowsUpInTheMetricsOnceTheWorkersAreStarted() throws Exception {
        Fixture f = fixture(provider("only", 0.0));
        f.jobs.submit(request("waiting 1"), "acme", null);
        f.jobs.submit(request("waiting 2"), "acme", null);
        JobWorkers idle = new JobWorkers(backend, f.chat, metrics, tracer, 1, 60_000, 3, 5_000, 50_000);

        // metrics are wired by start(); use a worker pool that starts and is stopped at once
        idle.start();
        idle.stop();

        assertThat(prometheus()).contains("mesh_jobs_queued").contains("mesh_jobs_running");
    }

    @Test
    void theErrorsMapToTheDocumentedStatuses() {
        assertThat(com.jyoka.modelmesh.api.ApiExceptionHandler.describe(new JobNotFoundException("x")).status())
                .isEqualTo(404);
        assertThat(com.jyoka.modelmesh.api.ApiExceptionHandler.describe(new JobQueueFullException(5)).status())
                .isEqualTo(503);
        assertThat(com.jyoka.modelmesh.api.ApiExceptionHandler.describe(new JobQueueFullException(5)).code())
                .isEqualTo("queue_full");
        assertThat(com.jyoka.modelmesh.api.ApiExceptionHandler.describe(new JobQueueFullException(5))
                .retryAfterSeconds()).isEqualTo(5);
    }
}
