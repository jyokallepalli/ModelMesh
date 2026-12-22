package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.idempotency.IdempotencyStore;
import com.jyoka.modelmesh.idempotency.InMemoryIdempotencyStore;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** An instance that dies while accepting a job must not hold the client's key for a minute. */
class JobSubmitClaimTest {

    /** Remembers how long the last claim said it would hold the key. */
    private static final class Recording implements IdempotencyStore {
        final InMemoryIdempotencyStore inner = new InMemoryIdempotencyStore(100);
        final AtomicLong lastHoldMs = new AtomicLong();

        @Override
        public Claim claim(String scopedKey, String fingerprint, long inProgressMs) {
            lastHoldMs.set(inProgressMs);
            return inner.claim(scopedKey, fingerprint, inProgressMs);
        }

        @Override
        public void complete(String scopedKey, String fingerprint, String body, long ttlMs) {
            inner.complete(scopedKey, fingerprint, body, ttlMs);
        }

        @Override
        public void release(String scopedKey) {
            inner.release(scopedKey);
        }
    }

    @Test
    void submitHoldsTheKeyForTheSubmitClaimNotForTheLongChatTime() {
        Recording store = new Recording();
        Metrics metrics = new Metrics();
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Gateway gateway = new Gateway(new Router(List.of(new MockProvider("only", 0, 0.0, 1.0)), "round-robin"),
                    caller, new CircuitBreakers(5, 60_000), metrics);
            ChatService chat = new ChatService(new RateLimiter(100, 100), new ResponseCache(10, 1000), gateway, metrics);
            IdempotencyService idempotency = new IdempotencyService(store, 86_400_000, 60_000, metrics);

            new JobService(new InMemoryJobBackend(60_000), chat, idempotency, 100, 7_000)
                    .submit(new JobRequest("p", "c", null, null, null, null, false), "acme", "key-1");
            assertThat(store.lastHoldMs.get()).isEqualTo(7_000);

            new JobService(new InMemoryJobBackend(60_000), chat, idempotency, 100)
                    .submit(new JobRequest("p", "c", null, null, null, null, false), "acme", "key-2");
            assertThat(store.lastHoldMs.get()).isEqualTo(10_000);

            idempotency.run("acme", "key-3", "fp", () -> "x");
            assertThat(store.lastHoldMs.get()).isEqualTo(60_000);
        }
    }
}
