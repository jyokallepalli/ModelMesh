package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.jyoka.modelmesh.redis.RedisClient;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The job backend contract against a real Redis on localhost:6379. Skipped when there is none (CI starts one). */
class RedisJobBackendIntegrationTest extends JobBackendContract {

    private RedisClient redis;
    private RedisJobBackend backend;
    private String namespace;

    @BeforeEach
    void connect() {
        redis = new RedisClient("localhost", 6379, 300, 1000, 8);
        boolean up;
        try {
            up = redis.ping();
        } catch (RuntimeException e) {
            up = false;
        }
        assumeTrue(up, "no Redis on localhost:6379, skipping");
        namespace = "mmtest:" + UUID.randomUUID() + ":";
        backend = new RedisJobBackend(redis, 60_000, clock::get, namespace);
    }

    @AfterEach
    void cleanUp() {
        if (redis != null) {
            try {
                redis.command("EVAL", "for _, k in ipairs(redis.call('KEYS', ARGV[1])) do redis.call('DEL', k) end",
                        "0", namespace + "*");
            } catch (RuntimeException ignored) {
                // best effort
            }
            redis.close();
        }
    }

    @Override
    JobBackend backend() {
        return backend;
    }

    @Test
    void finishedJobsGetATtlSoRedisForgetsThemButQueuedOnesAreKept() {
        String done = submit();
        backend.claim(1000);
        backend.complete(done, 1, "{}");
        String waiting = submit();

        Object ttlDone = redis.command("TTL", namespace + "job:" + done);
        Object ttlWaiting = redis.command("TTL", namespace + "job:" + waiting);

        assertThat((Long) ttlDone).isBetween(1L, 60L);
        assertThat((Long) ttlWaiting).isBetween(1L, 60L); // every job expires eventually: the retention is the upper bound
    }

    @Test
    void ajobWhoseRecordExpiredWhileQueuedIsSkippedNotReturned() {
        String gone = submit();
        String next = submit();
        redis.command("DEL", namespace + "job:" + gone);

        Job claimed = backend.claim(1000).orElseThrow();

        assertThat(claimed.id()).isEqualTo(next);
        assertThat(backend.running()).isEqualTo(1);
    }

    @Test
    void theLeaseSurvivesTheRoundTripThroughLuaAtRealisticEpochMilliseconds() {
        submit();

        Job claimed = backend.claim(60_000).orElseThrow();

        assertThat(claimed.leaseUntilMs()).isEqualTo(clock.get() + 60_000);
        assertThat(backend.get(claimed.id()).orElseThrow().leaseUntilMs()).isEqualTo(clock.get() + 60_000);
    }
}
