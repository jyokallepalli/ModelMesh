package com.jyoka.modelmesh.jobs;

import java.util.Optional;

/**
 * Where jobs live and how workers take them. Two implementations: in memory (one instance) and Redis
 * (shared by every instance, so any instance can run a job another one accepted).
 *
 * Delivery is at least once: a job whose worker stops answering (its lease runs out) is given to another
 * worker. A worker may therefore finish a job that was already given away; {@link #complete} and
 * {@link #fail} refuse unless the job is still running as that worker's attempt.
 */
public interface JobBackend {

    /** Stores the job (status QUEUED) and puts it at the back of the queue. */
    void submit(Job job);

    Optional<Job> get(String id);

    /**
     * Takes the job at the front of the queue: status RUNNING, attempts + 1, lease set to now + leaseMs.
     * Empty when nothing is waiting.
     */
    Optional<Job> claim(long leaseMs);

    /** Records the answer, if the job is still RUNNING as this attempt. */
    boolean complete(String id, int attempt, String resultJson);

    /** Records the failure, if the job is still RUNNING as this attempt. */
    boolean fail(String id, int attempt, String errorCode, String errorMessage, int errorStatus);

    /** Gives the job back (to the back of the queue) so it is tried again later, if it is still RUNNING as this attempt. */
    boolean retryLater(String id, int attempt);

    /**
     * Finds jobs whose lease has run out. Each goes back to the queue, or fails with job_lost when it has
     * already been tried maxAttempts times. Returns how many were found. Safe to call from every instance at once.
     */
    int recoverExpired(int maxAttempts);

    long queued();

    long running();
}
