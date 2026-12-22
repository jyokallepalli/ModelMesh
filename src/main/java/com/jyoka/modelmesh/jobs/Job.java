package com.jyoka.modelmesh.jobs;

/**
 * One asynchronous request, as stored. Times are epoch milliseconds, 0 when not reached yet.
 *
 * @param tenant       who submitted it (empty when authentication is off); only that tenant may read it
 * @param traceparent  the W3C trace context of the submitting request, so the work shows up in the same trace (or null)
 * @param attempts     how many times a worker has taken it (crashes and retries count)
 * @param leaseUntilMs while running: when another instance may assume the worker died and run it again
 * @param resultJson   the chat answer as JSON once succeeded
 * @param errorStatus  the HTTP status the same failure would have had on /v1/chat
 */
public record Job(String id, String tenant, JobStatus status, JobRequest request, String traceparent, int attempts,
                  long createdAtMs, long startedAtMs, long finishedAtMs, long leaseUntilMs, String resultJson,
                  String errorCode, String errorMessage, int errorStatus) {

    public static Job queued(String id, String tenant, JobRequest request, String traceparent, long nowMs) {
        return new Job(id, tenant == null ? "" : tenant, JobStatus.QUEUED, request, traceparent, 0, nowMs, 0, 0, 0,
                null, null, null, 0);
    }
}
