package com.jyoka.modelmesh.jobs;

import com.jyoka.modelmesh.api.ApiExceptionHandler;
import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.api.ChatResponse;
import com.jyoka.modelmesh.api.ChatResponseCodec;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.tracing.Span;
import com.jyoka.modelmesh.tracing.TraceContext;
import com.jyoka.modelmesh.tracing.Tracer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs queued jobs on background threads and recovers jobs whose worker disappeared.
 *
 * A job runs through the same {@link ChatService} as a normal request (cache, routing, failover, adaptive limits,
 * deadlines), without charging the rate limit again. If every provider is busy or down (502 or 503) the job goes
 * back to the end of the queue and is tried again after a pause, until it has been tried maxAttempts times.
 * Other failures (a bad request, a deadline, no capable provider) end the job as failed at once.
 * What the worker records is what the same request would have returned from /v1/chat.
 */
public class JobWorkers {
    private static final Logger log = LoggerFactory.getLogger(JobWorkers.class);

    private final JobBackend backend;
    private final ChatService chat;
    private final Metrics metrics;
    private final Tracer tracer;
    private final int workers;
    private final long leaseMs;
    private final int maxAttempts;
    private final long pollMs;
    private final long recoverEveryMs;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running;
    private volatile boolean stopping;

    public JobWorkers(JobBackend backend, ChatService chat, Metrics metrics, Tracer tracer, int workers,
                      long leaseMs, int maxAttempts, long pollMs, long recoverEveryMs) {
        this.backend = backend;
        this.chat = chat;
        this.metrics = metrics;
        this.tracer = tracer;
        this.workers = Math.max(1, workers);
        this.leaseMs = Math.max(1000, leaseMs);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.pollMs = Math.max(5, pollMs);
        this.recoverEveryMs = Math.max(50, recoverEveryMs);
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        stopping = false;
        metrics.setJobSource(() -> new long[] {backend.queued(), backend.running()});
        for (int i = 0; i < workers; i++) {
            threads.add(daemon("job-worker-" + i, this::workLoop));
        }
        threads.add(daemon("job-recovery", this::recoveryLoop));
        log.info("Job workers started: {} workers, lease {} ms, up to {} attempts per job", workers, leaseMs, maxAttempts);
    }

    public synchronized void stop() {
        running = false;
        stopping = true;
        for (Thread t : threads) {
            t.interrupt();
        }
        for (Thread t : threads) {
            try {
                t.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        threads.clear();
    }

    private Thread daemon(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void workLoop() {
        while (running) {
            try {
                Optional<Job> job = backend.claim(leaseMs);
                if (job.isEmpty()) {
                    Thread.sleep(pollMs);
                    continue;
                }
                runJob(job.get());
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                // the store is unreachable (or something unexpected): wait, then look again
                log.warn("Job worker could not reach the job store: {}", e.toString());
                if (!sleep(1000)) {
                    return;
                }
            }
        }
    }

    private void recoveryLoop() {
        while (running) {
            if (!sleep(recoverEveryMs)) {
                return;
            }
            try {
                int n = backend.recoverExpired(maxAttempts);
                if (n > 0) {
                    log.warn("Recovered {} jobs whose worker stopped answering", n);
                }
            } catch (RuntimeException e) {
                log.warn("Job recovery could not reach the job store: {}", e.toString());
            }
        }
    }

    private boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return !stopping;
        } catch (InterruptedException e) {
            return false;
        }
    }

    /** Runs one claimed job to its end. Package-visible so tests can drive it without threads. */
    void runJob(Job job) {
        Span span = tracer.startServer("job.run", TraceContext.parse(job.traceparent()));
        span.attr("mesh.job_id", job.id()).attr("mesh.job_attempt", job.attempts());
        if (!job.tenant().isEmpty()) {
            span.attr("mesh.tenant", job.tenant());
        }
        long start = System.nanoTime();
        try (Tracer.Scope ignored = tracer.open(span)) {
            JobRequest r = job.request();
            String tenant = job.tenant().isEmpty() ? null : job.tenant();
            RouteOptions options = RouteOptions.fromHeaders(r.routeBy(), r.require(), r.maxCostUsd(), r.timeoutMs(),
                    tenant);
            ChatService.ChatResult result = chat.askForJob(new ChatRequest(r.prompt(), r.clientId()), options,
                    r.bypassCache());
            long ms = (System.nanoTime() - start) / 1_000_000;
            ChatResponse response = new ChatResponse(result.text(), result.provider(), ms, result.attempts(),
                    result.failovers(), result.cache(), result.model(), result.usage(), result.finishReason(),
                    result.costUsd());
            boolean stored = backend.complete(job.id(), job.attempts(), ChatResponseCodec.toJson(response));
            span.attr("mesh.provider", result.provider());
            metrics.jobFinished(stored ? "succeeded" : "superseded");
        } catch (RuntimeException e) {
            if (stopping) {
                return; // shutting down: leave the job to be recovered when its lease runs out
            }
            handleFailure(job, e, span);
        } finally {
            span.end();
        }
    }

    private void handleFailure(Job job, RuntimeException e, Span span) {
        ApiExceptionHandler.Rendered rendered = ApiExceptionHandler.describe(e);
        int status = rendered == null ? 500 : rendered.status();
        String code = rendered == null ? "internal_error" : rendered.code();
        // do not show the text of an unexpected exception to the client
        String message = rendered == null ? "the job failed because of an internal error" : rendered.message();
        span.attr("mesh.outcome", code).error(message);
        boolean retryable = (status == 502 || status == 503) && job.attempts() < maxAttempts;
        try {
            if (retryable) {
                if (sleep(Math.min(5000, 200L << Math.min(10, job.attempts() - 1)))) {
                    metrics.jobFinished(backend.retryLater(job.id(), job.attempts()) ? "retried" : "superseded");
                }
            } else {
                boolean stored = backend.fail(job.id(), job.attempts(), code, message, status);
                metrics.jobFinished(stored ? "failed" : "superseded");
                if (rendered == null) {
                    log.error("Job {} failed with an unexpected error", job.id(), e);
                }
            }
        } catch (RuntimeException storeError) {
            log.warn("Could not record the outcome of job {}: {}", job.id(), storeError.toString());
        }
    }
}
