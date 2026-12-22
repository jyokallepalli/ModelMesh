package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.idempotency.InMemoryIdempotencyStore;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

class JobControllerTest {

    private final Metrics metrics = new Metrics();
    private final InMemoryJobBackend backend = new InMemoryJobBackend(600_000);

    private JobController controller(ResilientCaller caller, JobWorkers[] workersOut) {
        Router router = new Router(List.of(new MockProvider("only", 0, 0.0, 1.0)), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
        ChatService chat = new ChatService(new RateLimiter(1000, 1000), new ResponseCache(100, 60_000), gateway, metrics);
        JobService jobs = new JobService(backend, chat,
                new IdempotencyService(new InMemoryIdempotencyStore(100), 60_000, 5_000, metrics), 100);
        workersOut[0] = new JobWorkers(backend, chat, metrics, com.jyoka.modelmesh.tracing.Tracer.noop(), 1, 60_000, 3,
                10, 50);
        return new JobController(jobs);
    }

    private static Caller user(String tenant) {
        return new Caller(tenant, Role.USER);
    }

    @Test
    void postAnswers202WithTheJobIdAndALocation() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            JobController c = controller(caller, new JobWorkers[1]);

            ResponseEntity<Map<String, Object>> response = c.submit(new ChatRequest("hello", "c"), null, null, null,
                    null, null, null, user("acme"));

            assertThat(response.getStatusCode().value()).isEqualTo(202);
            String id = (String) response.getBody().get("id");
            assertThat(id).startsWith("job_").hasSize(28);
            assertThat(response.getBody().get("status")).isEqualTo("queued");
            assertThat(response.getHeaders().getFirst("Location")).isEqualTo("/v1/jobs/" + id);
            assertThat(response.getHeaders().getFirst("Idempotent-Replay")).isNull();
        }
    }

    @Test
    void aRepeatWithTheSameKeyIsMarkedAsReplayAndHasTheSameId() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            JobController c = controller(caller, new JobWorkers[1]);

            var first = c.submit(new ChatRequest("hello", "c"), null, null, null, null, null, "k1", user("acme"));
            var second = c.submit(new ChatRequest("hello", "c"), null, null, null, null, null, "k1", user("acme"));

            assertThat(second.getBody().get("id")).isEqualTo(first.getBody().get("id"));
            assertThat(second.getHeaders().getFirst("Idempotent-Replay")).isEqualTo("true");
            assertThat(backend.queued()).isEqualTo(1);
        }
    }

    @Test
    void getShowsTheJobThroughItsLife() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            JobWorkers[] w = new JobWorkers[1];
            JobController c = controller(caller, w);
            String id = (String) c.submit(new ChatRequest("show me", "c"), null, null, null, null, null, null,
                    user("acme")).getBody().get("id");

            Map<String, Object> queued = c.get(id, user("acme"));
            assertThat(queued.get("status")).isEqualTo("queued");
            assertThat(queued.get("attempts")).isEqualTo(0);
            assertThat(queued.containsKey("result")).isFalse();
            assertThat((String) queued.get("createdAt")).endsWith("Z");

            w[0].runJob(backend.claim(60_000).orElseThrow());

            Map<String, Object> done = c.get(id, user("acme"));
            assertThat(done.get("status")).isEqualTo("succeeded");
            assertThat(done.containsKey("startedAt")).isTrue();
            assertThat(done.containsKey("finishedAt")).isTrue();
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) done.get("result");
            assertThat(result.get("text")).isEqualTo("[only] echo: show me");
        }
    }

    @Test
    void anotherTenantGetsNotFound() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            JobController c = controller(caller, new JobWorkers[1]);
            String id = (String) c.submit(new ChatRequest("mine", "c"), null, null, null, null, null, null,
                    user("acme")).getBody().get("id");

            assertThatThrownBy(() -> c.get(id, user("globex"))).isInstanceOf(JobNotFoundException.class);
        }
    }

    @Test
    void theHeadersAreStoredWithTheJobAndBlankOnesAreDropped() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            JobController c = controller(caller, new JobWorkers[1]);

            var response = c.submit(new ChatRequest("p", "c"), "cost", "No-Cache", "reasoning", "  ", "3000", null,
                    user("acme"));

            // a "reasoning" request cannot be served by the only provider, but accepting it is fine: it fails later
            Job job = backend.get((String) response.getBody().get("id")).orElseThrow();
            assertThat(job.request().routeBy()).isEqualTo("cost");
            assertThat(job.request().bypassCache()).isTrue();
            assertThat(job.request().require()).isEqualTo("reasoning");
            assertThat(job.request().maxCostUsd()).isNull();
            assertThat(job.request().timeoutMs()).isEqualTo("3000");
        }
    }
}
