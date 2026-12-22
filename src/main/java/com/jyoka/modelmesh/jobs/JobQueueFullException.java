package com.jyoka.modelmesh.jobs;

/** Too many jobs are waiting. The client should try again later. */
public class JobQueueFullException extends RuntimeException {
    public JobQueueFullException(long limit) {
        super("the job queue is full (" + limit + " jobs waiting); try again later");
    }
}
