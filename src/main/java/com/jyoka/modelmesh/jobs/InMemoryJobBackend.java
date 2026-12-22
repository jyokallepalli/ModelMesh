package com.jyoka.modelmesh.jobs;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/** One-instance job store. Finished jobs are forgotten after the retention time. */
public class InMemoryJobBackend implements JobBackend {

    private final LongSupplier clockMs;
    private final long retentionMs;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final ArrayDeque<String> queue = new ArrayDeque<>();

    public InMemoryJobBackend(long retentionMs) {
        this(retentionMs, System::currentTimeMillis);
    }

    public InMemoryJobBackend(long retentionMs, LongSupplier clockMs) {
        this.retentionMs = Math.max(1, retentionMs);
        this.clockMs = clockMs;
    }

    @Override
    public synchronized void submit(Job job) {
        purge();
        jobs.put(job.id(), job);
        queue.addLast(job.id());
    }

    @Override
    public synchronized Optional<Job> get(String id) {
        purge();
        return Optional.ofNullable(jobs.get(id));
    }

    @Override
    public synchronized Optional<Job> claim(long leaseMs) {
        while (!queue.isEmpty()) {
            String id = queue.pollFirst();
            Job job = jobs.get(id);
            if (job == null || job.status() != JobStatus.QUEUED) {
                continue;
            }
            long now = clockMs.getAsLong();
            Job running = new Job(id, job.tenant(), JobStatus.RUNNING, job.request(), job.traceparent(),
                    job.attempts() + 1, job.createdAtMs(), now, 0, now + leaseMs, null, null, null, 0);
            jobs.put(id, running);
            return Optional.of(running);
        }
        return Optional.empty();
    }

    @Override
    public synchronized boolean complete(String id, int attempt, String resultJson) {
        Job job = owned(id, attempt);
        if (job == null) {
            return false;
        }
        jobs.put(id, new Job(id, job.tenant(), JobStatus.SUCCEEDED, job.request(), job.traceparent(), job.attempts(),
                job.createdAtMs(), job.startedAtMs(), clockMs.getAsLong(), 0, resultJson, null, null, 0));
        return true;
    }

    @Override
    public synchronized boolean fail(String id, int attempt, String errorCode, String errorMessage, int errorStatus) {
        Job job = owned(id, attempt);
        if (job == null) {
            return false;
        }
        jobs.put(id, failed(job, errorCode, errorMessage, errorStatus));
        return true;
    }

    @Override
    public synchronized boolean retryLater(String id, int attempt) {
        Job job = owned(id, attempt);
        if (job == null) {
            return false;
        }
        jobs.put(id, requeued(job));
        queue.addLast(id);
        return true;
    }

    @Override
    public synchronized int recoverExpired(int maxAttempts) {
        long now = clockMs.getAsLong();
        int found = 0;
        for (Job job : new java.util.ArrayList<>(jobs.values())) {
            if (job.status() == JobStatus.RUNNING && job.leaseUntilMs() < now) {
                found++;
                if (job.attempts() >= maxAttempts) {
                    jobs.put(job.id(), failed(job, "job_lost",
                            "the worker running this job stopped answering and the attempts are used up", 502));
                } else {
                    jobs.put(job.id(), requeued(job));
                    queue.addLast(job.id());
                }
            }
        }
        return found;
    }

    @Override
    public synchronized long queued() {
        return jobs.values().stream().filter(j -> j.status() == JobStatus.QUEUED).count();
    }

    @Override
    public synchronized long running() {
        return jobs.values().stream().filter(j -> j.status() == JobStatus.RUNNING).count();
    }

    private Job owned(String id, int attempt) {
        Job job = jobs.get(id);
        return job != null && job.status() == JobStatus.RUNNING && job.attempts() == attempt ? job : null;
    }

    private Job failed(Job job, String code, String message, int status) {
        return new Job(job.id(), job.tenant(), JobStatus.FAILED, job.request(), job.traceparent(), job.attempts(),
                job.createdAtMs(), job.startedAtMs(), clockMs.getAsLong(), 0, null, code, message, status);
    }

    private static Job requeued(Job job) {
        return new Job(job.id(), job.tenant(), JobStatus.QUEUED, job.request(), job.traceparent(), job.attempts(),
                job.createdAtMs(), job.startedAtMs(), 0, 0, null, null, null, 0);
    }

    private void purge() {
        long cutoff = clockMs.getAsLong() - retentionMs;
        Iterator<Job> it = jobs.values().iterator();
        while (it.hasNext()) {
            Job j = it.next();
            if (j.status().finished() && j.finishedAtMs() < cutoff) {
                it.remove();
            }
        }
    }
}
