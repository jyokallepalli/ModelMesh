package com.jyoka.modelmesh.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class InMemoryIdempotencyStoreTest extends IdempotencyStoreContract {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final InMemoryIdempotencyStore store = new InMemoryIdempotencyStore(1000, now::get);

    @Override
    IdempotencyStore store() {
        return store;
    }

    @Override
    void advance(long ms) {
        now.addAndGet(ms);
    }

    @Test
    void theStoreIsBoundedAndForgetsTheOldestFirst() {
        InMemoryIdempotencyStore small = new InMemoryIdempotencyStore(3, now::get);
        for (int i = 0; i < 3; i++) {
            small.claim("k" + i, "fp", 60_000);
            small.complete("k" + i, "fp", "b" + i, 60_000);
        }

        small.claim("k3", "fp", 60_000);

        assertThat(small.size()).isEqualTo(3);
        assertThat(small.claim("k0", "fp", 60_000).kind()).isEqualTo(IdempotencyStore.Kind.NEW); // k0 was forgotten
        assertThat(small.claim("k2", "fp", 60_000).kind()).isEqualTo(IdempotencyStore.Kind.REPLAY);
    }

    @Test
    void expiredEntriesAreDroppedBeforeLiveOnes() {
        InMemoryIdempotencyStore small = new InMemoryIdempotencyStore(2, now::get);
        small.claim("old", "fp", 100);
        small.claim("live", "fp", 60_000);
        now.addAndGet(500);

        small.claim("new", "fp", 60_000);

        assertThat(small.claim("live", "fp", 60_000).kind()).isEqualTo(IdempotencyStore.Kind.IN_PROGRESS);
    }
}
