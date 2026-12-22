package com.jyoka.modelmesh.jobs;

import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.idempotency.Fingerprint;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.tracing.Span;
import com.jyoka.modelmesh.tracing.Tracer;
import com.jyoka.modelmesh.util.MiniJson;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Accepting jobs and reading their state. Running them is {@link JobWorkers}.
 * The rate limit is charged here, once, when the job is accepted.
 */
public class JobService {
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Submitted(String id, boolean replay) {}

    private final JobBackend backend;
    private final ChatService chat;
    private final IdempotencyService idempotency;
    private final long maxQueued;
    private final long submitClaimMs;

    public JobService(JobBackend backend, ChatService chat, IdempotencyService idempotency, long maxQueued) {
        this(backend, chat, idempotency, maxQueued, 10_000);
    }

    /**
     * submitClaimMs is how long an Idempotency-Key stays "in progress" while a submit runs. Accepting a job takes
     * milliseconds, so this is short: if the instance dies in the middle, the client's retry is only held back this long.
     */
    public JobService(JobBackend backend, ChatService chat, IdempotencyService idempotency, long maxQueued,
                      long submitClaimMs) {
        this.backend = backend;
        this.chat = chat;
        this.idempotency = idempotency;
        this.maxQueued = Math.max(1, maxQueued);
        this.submitClaimMs = Math.max(1, submitClaimMs);
    }

    /**
     * Accepts a job. With an idempotency key, sending the same request again returns the same job id and
     * does not queue a second job.
     */
    public Submitted submit(JobRequest request, String tenant, String idempotencyKey) {
        // a bad header is a 400 now, not a failed job later
        RouteOptions.fromHeaders(request.routeBy(), request.require(), request.maxCostUsd(), request.timeoutMs(), tenant);
        Supplier<String> accept = () -> {
            chat.checkRateLimit(tenant, request.clientId());
            chat.checkBudget(tenant); // a tenant with no budget left learns it now, not from a failed job later
            if (backend.queued() >= maxQueued) {
                throw new JobQueueFullException(maxQueued);
            }
            String id = newId();
            Span current = Tracer.current();
            String traceparent = current.recording() ? current.context().header() : null;
            backend.submit(Job.queued(id, tenant, request, traceparent, System.currentTimeMillis()));
            return id;
        };
        if (idempotencyKey == null) {
            return new Submitted(accept.get(), false);
        }
        String fingerprint = Fingerprint.of("job", request.prompt(), request.clientId(), request.routeBy(),
                request.require(), request.maxCostUsd(), request.timeoutMs(), Boolean.toString(request.bypassCache()));
        IdempotencyService.Result result = idempotency.run(tenant, idempotencyKey, fingerprint, accept, submitClaimMs);
        return new Submitted(result.body(), result.replay());
    }

    /** The job, if it exists and belongs to this tenant; otherwise {@link JobNotFoundException}. */
    public Job get(String tenant, String id) {
        Job job = backend.get(id).orElseThrow(() -> new JobNotFoundException(id));
        if (!job.tenant().equals(tenant == null ? "" : tenant)) {
            throw new JobNotFoundException(id);
        }
        return job;
    }

    private static String newId() {
        byte[] b = new byte[12];
        RANDOM.nextBytes(b);
        StringBuilder sb = new StringBuilder("job_");
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    /** The job as the API shows it. */
    public static Map<String, Object> view(Job job) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", job.id());
        m.put("status", job.status().wire());
        m.put("attempts", job.attempts());
        m.put("createdAt", time(job.createdAtMs()));
        if (job.startedAtMs() > 0) {
            m.put("startedAt", time(job.startedAtMs()));
        }
        if (job.finishedAtMs() > 0) {
            m.put("finishedAt", time(job.finishedAtMs()));
        }
        if (job.status() == JobStatus.SUCCEEDED && job.resultJson() != null) {
            m.put("result", MiniJson.parse(job.resultJson()));
        }
        if (job.status() == JobStatus.FAILED) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", job.errorCode());
            error.put("message", job.errorMessage());
            error.put("status", job.errorStatus());
            m.put("error", error);
        }
        return m;
    }

    private static String time(long epochMs) {
        return Instant.ofEpochMilli(epochMs).toString();
    }
}
