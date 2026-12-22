package com.jyoka.modelmesh.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/** What every store must do, whether it is in memory or in Redis. */
abstract class IdempotencyStoreContract {

    abstract IdempotencyStore store();

    /** Lets time pass for the store under test (a fake clock, or a real sleep). */
    abstract void advance(long ms);

    private static String key() {
        return "t|" + UUID.randomUUID();
    }

    @Test
    void aFreeKeyIsTakenOnceAndTheNextCallerSeesItRunning() {
        String k = key();

        assertThat(store().claim(k, "fp", 5000).kind()).isEqualTo(IdempotencyStore.Kind.NEW);
        assertThat(store().claim(k, "fp", 5000).kind()).isEqualTo(IdempotencyStore.Kind.IN_PROGRESS);
    }

    @Test
    void afterCompleteTheSameRequestGetsTheStoredBodyBack() {
        String k = key();
        store().claim(k, "fp", 5000);

        store().complete(k, "fp", "{\"text\":\"hi\\nthere\"}\nsecond line", 60_000);

        IdempotencyStore.Claim again = store().claim(k, "fp", 5000);
        assertThat(again.kind()).isEqualTo(IdempotencyStore.Kind.REPLAY);
        assertThat(again.body()).isEqualTo("{\"text\":\"hi\\nthere\"}\nsecond line");
    }

    @Test
    void aDifferentRequestOnTheSameKeyIsAMismatchWhileRunningAndAfter() {
        String k = key();
        store().claim(k, "fp-1", 5000);

        assertThat(store().claim(k, "fp-2", 5000).kind()).isEqualTo(IdempotencyStore.Kind.MISMATCH);
        store().complete(k, "fp-1", "body", 60_000);
        assertThat(store().claim(k, "fp-2", 5000).kind()).isEqualTo(IdempotencyStore.Kind.MISMATCH);
    }

    @Test
    void releaseFreesTheKeySoTheRequestCanRunAgain() {
        String k = key();
        store().claim(k, "fp", 5000);

        store().release(k);

        assertThat(store().claim(k, "fp", 5000).kind()).isEqualTo(IdempotencyStore.Kind.NEW);
    }

    @Test
    void aRunningClaimThatIsNeverFinishedExpiresSoACrashedCallerCannotBlockTheKey() {
        String k = key();
        store().claim(k, "fp", 200);

        advance(400);

        assertThat(store().claim(k, "fp", 5000).kind()).isEqualTo(IdempotencyStore.Kind.NEW);
    }

    @Test
    void aStoredAnswerExpiresAfterItsTtl() {
        String k = key();
        store().claim(k, "fp", 5000);
        store().complete(k, "fp", "body", 200);

        advance(400);

        assertThat(store().claim(k, "fp", 5000).kind()).isEqualTo(IdempotencyStore.Kind.NEW);
    }

    @Test
    void keysAreIndependent() {
        String a = key();
        String b = key();
        store().claim(a, "fp", 5000);
        store().complete(a, "fp", "A", 60_000);

        assertThat(store().claim(b, "fp", 5000).kind()).isEqualTo(IdempotencyStore.Kind.NEW);
        assertThat(store().claim(a, "fp", 5000).body()).isEqualTo("A");
    }

    @Test
    void whenManyCallersRaceForOneKeyExactlyOneWins() throws Exception {
        String k = key();
        int callers = 24;
        CountDownLatch go = new CountDownLatch(1);
        List<IdempotencyStore.Kind> kinds = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                kinds.add(store().claim(k, "fp", 10_000).kind());
            });
            threads.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }

        assertThat(kinds).hasSize(callers);
        assertThat(kinds.stream().filter(x -> x == IdempotencyStore.Kind.NEW).count()).isEqualTo(1L);
        assertThat(kinds.stream().filter(x -> x == IdempotencyStore.Kind.IN_PROGRESS).count())
                .isEqualTo((long) callers - 1);
    }
}
