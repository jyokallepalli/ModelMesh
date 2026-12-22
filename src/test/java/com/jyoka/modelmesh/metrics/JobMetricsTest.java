package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JobMetricsTest {

    private static String export(Metrics m) {
        StringBuilder sb = new StringBuilder();
        m.writePrometheus(sb);
        return sb.toString();
    }

    @Test
    void queueDepthAndFinishedCountsAreExported() {
        Metrics m = new Metrics();
        m.setJobSource(() -> new long[] {7, 2});
        m.jobFinished("succeeded");
        m.jobFinished("succeeded");
        m.jobFinished("failed");

        String text = export(m);

        assertThat(text).contains("# TYPE mesh_jobs_queued gauge").contains("mesh_jobs_queued 7");
        assertThat(text).contains("mesh_jobs_running 2");
        assertThat(text).contains("mesh_jobs_finished_total{outcome=\"succeeded\"} 2");
        assertThat(text).contains("mesh_jobs_finished_total{outcome=\"failed\"} 1");
    }

    @Test
    void ifTheQueuesStoreIsUnreachableTheGaugesAreLeftOutAndTheScrapeStillWorks() {
        Metrics m = new Metrics();
        m.setJobSource(() -> {
            throw new IllegalStateException("redis is down");
        });
        m.jobFinished("succeeded");

        String text = export(m);

        assertThat(text).doesNotContain("mesh_jobs_queued");
        assertThat(text).contains("mesh_jobs_finished_total{outcome=\"succeeded\"} 1");
    }

    @Test
    void withNoJobsAndNoKeysNothingIsExported() {
        String text = export(new Metrics());

        assertThat(text).doesNotContain("mesh_jobs").doesNotContain("mesh_idempotent");
    }

    @Test
    void idempotencyResultsAreExported() {
        Metrics m = new Metrics();
        m.idempotency("new");
        m.idempotency("replay");
        m.idempotency("replay");

        String text = export(m);

        assertThat(text).contains("mesh_idempotent_requests_total{result=\"new\"} 1");
        assertThat(text).contains("mesh_idempotent_requests_total{result=\"replay\"} 2");
    }
}
