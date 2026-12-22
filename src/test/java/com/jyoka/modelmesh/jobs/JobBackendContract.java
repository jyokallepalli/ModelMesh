package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** What every job backend must do, in memory or in Redis. Time is a fake clock set to a realistic epoch. */
abstract class JobBackendContract {

    final AtomicLong clock = new AtomicLong(1_766_000_000_000L);

    abstract JobBackend backend();

    private int counter;

    Job job(String id) {
        return Job.queued(id, "acme", new JobRequest("prompt " + id, "c", null, null, null, null, false), null,
                clock.get());
    }

    String submit() {
        String id = "job_" + (counter++) + "_" + Long.toHexString(System.nanoTime());
        backend().submit(job(id));
        return id;
    }

    @Test
    void aSubmittedJobCanBeReadBackQueuedWithItsRequest() {
        JobRequest request = new JobRequest("line1\nline2 \"quoted\" \u00e9\u4e2d", "client-1", "cost",
                "reasoning,long-context", "0.002", "5000", true);
        backend().submit(Job.queued("job_a", "acme", request, "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                clock.get()));

        Job read = backend().get("job_a").orElseThrow();

        assertThat(read.status()).isEqualTo(JobStatus.QUEUED);
        assertThat(read.tenant()).isEqualTo("acme");
        assertThat(read.request()).isEqualTo(request);
        assertThat(read.traceparent()).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        assertThat(read.attempts()).isZero();
        assertThat(read.createdAtMs()).isEqualTo(clock.get());
    }

    @Test
    void anUnknownJobIsEmpty() {
        assertThat(backend().get("job_missing")).isEmpty();
    }

    @Test
    void anEmptyQueueClaimsNothing() {
        assertThat(backend().claim(1000)).isEmpty();
    }

    @Test
    void jobsAreTakenInTheOrderTheyWereSubmitted() {
        String a = submit();
        String b = submit();
        String c = submit();

        assertThat(backend().claim(1000).orElseThrow().id()).isEqualTo(a);
        assertThat(backend().claim(1000).orElseThrow().id()).isEqualTo(b);
        assertThat(backend().claim(1000).orElseThrow().id()).isEqualTo(c);
        assertThat(backend().claim(1000)).isEmpty();
    }

    @Test
    void claimingMarksTheJobRunningCountsTheAttemptAndSetsALease() {
        String id = submit();
        clock.addAndGet(250);

        Job claimed = backend().claim(30_000).orElseThrow();

        assertThat(claimed.id()).isEqualTo(id);
        assertThat(claimed.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(claimed.attempts()).isEqualTo(1);
        assertThat(claimed.startedAtMs()).isEqualTo(clock.get());
        assertThat(claimed.leaseUntilMs()).isEqualTo(clock.get() + 30_000);
        assertThat(backend().get(id).orElseThrow().status()).isEqualTo(JobStatus.RUNNING);
    }

    @Test
    void completeStoresTheResult() {
        String id = submit();
        Job claimed = backend().claim(1000).orElseThrow();
        clock.addAndGet(40);

        boolean stored = backend().complete(id, claimed.attempts(), "{\"text\":\"answer \\\"x\\\"\\nmore\"}");

        Job done = backend().get(id).orElseThrow();
        assertThat(stored).isTrue();
        assertThat(done.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(done.resultJson()).isEqualTo("{\"text\":\"answer \\\"x\\\"\\nmore\"}");
        assertThat(done.finishedAtMs()).isEqualTo(clock.get());
        assertThat(backend().running()).isZero();
    }

    @Test
    void aFinishedJobCannotBeFinishedAgainOrByTheWrongAttempt() {
        String id = submit();
        Job claimed = backend().claim(1000).orElseThrow();

        assertThat(backend().complete(id, claimed.attempts() + 1, "{}")).isFalse();
        assertThat(backend().complete(id, claimed.attempts(), "{\"first\":true}")).isTrue();
        assertThat(backend().complete(id, claimed.attempts(), "{\"second\":true}")).isFalse();
        assertThat(backend().fail(id, claimed.attempts(), "x", "y", 500)).isFalse();
        assertThat(backend().get(id).orElseThrow().resultJson()).isEqualTo("{\"first\":true}");
    }

    @Test
    void aJobThatIsNotRunningCannotBeFinished() {
        String id = submit();

        assertThat(backend().complete(id, 1, "{}")).isFalse();
        assertThat(backend().complete("job_missing", 1, "{}")).isFalse();
    }

    @Test
    void failStoresTheErrorAndLeavesNoLease() {
        String id = submit();
        Job claimed = backend().claim(1000).orElseThrow();

        boolean stored = backend().fail(id, claimed.attempts(), "no_capable_provider", "nothing has \"reasoning\"", 422);

        Job failed = backend().get(id).orElseThrow();
        assertThat(stored).isTrue();
        assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failed.errorCode()).isEqualTo("no_capable_provider");
        assertThat(failed.errorMessage()).isEqualTo("nothing has \"reasoning\"");
        assertThat(failed.errorStatus()).isEqualTo(422);
        assertThat(failed.leaseUntilMs()).isZero();
        assertThat(backend().running()).isZero();
    }

    @Test
    void retryLaterPutsTheJobBehindThoseAlreadyWaiting() {
        String a = submit();
        String b = submit();
        Job first = backend().claim(1000).orElseThrow();
        assertThat(first.id()).isEqualTo(a);

        assertThat(backend().retryLater(a, first.attempts())).isTrue();

        assertThat(backend().get(a).orElseThrow().status()).isEqualTo(JobStatus.QUEUED);
        assertThat(backend().claim(1000).orElseThrow().id()).isEqualTo(b);
        Job again = backend().claim(1000).orElseThrow();
        assertThat(again.id()).isEqualTo(a);
        assertThat(again.attempts()).isEqualTo(2);
    }

    @Test
    void anExpiredLeaseSendsTheJobBackToTheQueueButALiveOneIsLeftAlone() {
        String dead = submit();
        String alive = submit();
        backend().claim(1_000);     // dead: lease 1 s
        backend().claim(600_000);   // alive: lease 10 min
        clock.addAndGet(5_000);

        int recovered = backend().recoverExpired(3);

        assertThat(recovered).isEqualTo(1);
        assertThat(backend().get(dead).orElseThrow().status()).isEqualTo(JobStatus.QUEUED);
        assertThat(backend().get(alive).orElseThrow().status()).isEqualTo(JobStatus.RUNNING);
        Job retried = backend().claim(1000).orElseThrow();
        assertThat(retried.id()).isEqualTo(dead);
        assertThat(retried.attempts()).isEqualTo(2);
        assertThat(backend().recoverExpired(3)).isZero();
    }

    @Test
    void whenTheAttemptsAreUsedUpALostJobFailsAsJobLost() {
        String id = submit();
        for (int attempt = 1; attempt <= 3; attempt++) {
            Job claimed = backend().claim(1_000).orElseThrow();
            assertThat(claimed.attempts()).isEqualTo(attempt);
            clock.addAndGet(5_000);
            assertThat(backend().recoverExpired(3)).isEqualTo(1);
        }

        Job lost = backend().get(id).orElseThrow();

        assertThat(lost.status()).isEqualTo(JobStatus.FAILED);
        assertThat(lost.errorCode()).isEqualTo("job_lost");
        assertThat(lost.errorStatus()).isEqualTo(502);
        assertThat(backend().claim(1000)).isEmpty();
        assertThat(backend().running()).isZero();
        assertThat(backend().queued()).isZero();
    }

    @Test
    void aSlowWorkerThatWakesUpAfterItsJobWasGivenAwayCannotOverwriteTheNewOwner() {
        String id = submit();
        Job slow = backend().claim(1_000).orElseThrow();
        clock.addAndGet(5_000);
        backend().recoverExpired(3);
        Job fresh = backend().claim(60_000).orElseThrow();

        assertThat(backend().complete(id, slow.attempts(), "{\"from\":\"slow\"}")).isFalse();
        assertThat(backend().complete(id, fresh.attempts(), "{\"from\":\"fresh\"}")).isTrue();

        assertThat(backend().get(id).orElseThrow().resultJson()).isEqualTo("{\"from\":\"fresh\"}");
    }

    @Test
    void queuedAndRunningAreCounted() {
        submit();
        submit();
        submit();
        backend().claim(1000);

        assertThat(backend().queued()).isEqualTo(2);
        assertThat(backend().running()).isEqualTo(1);
    }

    @Test
    void manyWorkersClaimingAtOnceTakeEveryJobExactlyOnce() throws Exception {
        int jobs = 60;
        Set<String> submitted = new HashSet<>();
        for (int i = 0; i < jobs; i++) {
            submitted.add(submit());
        }
        CountDownLatch go = new CountDownLatch(1);
        List<String> claimed = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                while (true) {
                    Optional<Job> j = backend().claim(60_000);
                    if (j.isEmpty()) {
                        return;
                    }
                    claimed.add(j.get().id());
                }
            });
            threads.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }

        assertThat(claimed).hasSize(jobs);
        assertThat(new HashSet<>(claimed)).isEqualTo(submitted);
    }

    @Test
    void severalInstancesRecoveringAtTheSameTimeRequeueEachJobOnce() throws Exception {
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 6; i++) {
            ids.add(submit());
        }
        for (int i = 0; i < 6; i++) {
            backend().claim(1_000);
        }
        clock.addAndGet(5_000);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger recovered = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < 6; w++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                recovered.addAndGet(backend().recoverExpired(3));
            });
            threads.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }

        assertThat(recovered.get()).isEqualTo(6);
        assertThat(backend().queued()).isEqualTo(6);
        Set<String> again = new HashSet<>();
        Optional<Job> next;
        while ((next = backend().claim(60_000)).isPresent()) {
            assertThat(next.get().attempts()).isEqualTo(2);
            again.add(next.get().id());
        }
        assertThat(again).isEqualTo(ids);
    }
}
