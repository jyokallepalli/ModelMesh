package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class InMemoryJobBackendTest extends JobBackendContract {

    private final InMemoryJobBackend backend = new InMemoryJobBackend(60_000, clock::get);

    @Override
    JobBackend backend() {
        return backend;
    }

    @Test
    void finishedJobsAreForgottenAfterTheRetentionTimeButUnfinishedOnesAreNot() {
        String done = submit();
        backend.claim(1000);
        backend.complete(done, 1, "{}");
        String waiting = submit();
        clock.addAndGet(61_000);

        assertThat(backend.get(done)).isEmpty();
        assertThat(backend.get(waiting)).isPresent();
    }
}
