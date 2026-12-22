package com.jyoka.modelmesh.jobs;

import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.redis.RedisClient;
import com.jyoka.modelmesh.tracing.Tracer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * The asynchronous job API: POST /v1/jobs, GET /v1/jobs/{id}, and the workers behind it.
 * Off by default (mesh.jobs.enabled=true). Jobs are kept in memory, or in Redis when mesh.redis.enabled=true,
 * which is what lets every gateway instance take jobs from one shared queue.
 */
@Configuration
@Conditional(JobsEnabledCondition.class)
public class JobsConfig {

    @Bean
    public JobBackend jobBackend(RedisClient redis,
                                 @Value("${mesh.redis.enabled:false}") boolean redisEnabled,
                                 @Value("${mesh.jobs.retention-seconds:86400}") long retentionSeconds) {
        long retentionMs = Math.max(1, retentionSeconds) * 1000;
        return redisEnabled ? new RedisJobBackend(redis, retentionMs) : new InMemoryJobBackend(retentionMs);
    }

    @Bean
    public JobService jobService(JobBackend backend, ChatService chat, IdempotencyService idempotency,
                                 @Value("${mesh.jobs.max-queued:10000}") long maxQueued,
                                 @Value("${mesh.jobs.submit-claim-seconds:10}") long submitClaimSeconds) {
        return new JobService(backend, chat, idempotency, maxQueued, Math.max(1, submitClaimSeconds) * 1000);
    }

    @Bean(initMethod = "start", destroyMethod = "stop")
    public JobWorkers jobWorkers(JobBackend backend, ChatService chat, Metrics metrics, Tracer tracer,
                                 @Value("${mesh.jobs.workers:4}") int workers,
                                 @Value("${mesh.jobs.lease-ms:60000}") long leaseMs,
                                 @Value("${mesh.jobs.max-attempts:3}") int maxAttempts,
                                 @Value("${mesh.jobs.poll-ms:100}") long pollMs,
                                 @Value("${mesh.jobs.recover-interval-ms:5000}") long recoverEveryMs) {
        return new JobWorkers(backend, chat, metrics, tracer, workers, leaseMs, maxAttempts, pollMs, recoverEveryMs);
    }
}
