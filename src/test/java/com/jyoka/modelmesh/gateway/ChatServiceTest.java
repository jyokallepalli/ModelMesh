package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ChatServiceTest {

    /** Counts calls, can be switched down, and can be slow. */
    private static class TestProvider implements Provider {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean down = new AtomicBoolean();
        private final long latencyMs;

        TestProvider(long latencyMs) {
            this.latencyMs = latencyMs;
        }

        public String name() {
            return "mock-a";
        }

        public String chat(ChatRequest request) {
            calls.incrementAndGet();
            try {
                Thread.sleep(latencyMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (down.get()) {
                throw new ProviderException("mock-a is down");
            }
            return "answer to: " + request.prompt();
        }
    }

    private final AtomicLong nowNanos = new AtomicLong();

    private ChatService service(ResilientCaller caller, TestProvider provider,
                                RateLimiter limiter, ResponseCache cache) {
        Gateway gateway = new Gateway(new Router(List.of(provider), "round-robin"), caller,
                new CircuitBreakers(100, 60_000));
        return new ChatService(limiter, cache, gateway);
    }

    private ChatService service(ResilientCaller caller, TestProvider provider) {
        return service(caller, provider, new RateLimiter(1000, 1000),
                new ResponseCache(100, 60_000, nowNanos::get));
    }

    private static ChatRequest request(String prompt) {
        return new ChatRequest(prompt, "client-1");
    }

    @Test
    void secondIdenticalRequestIsServedFromTheCache() {
        TestProvider provider = new TestProvider(0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, provider);

            ChatService.ChatResult first = service.handle(request("hello"), null, false);
            ChatService.ChatResult second = service.handle(request("hello"), null, false);

            assertThat(first.cache()).isEqualTo("miss");
            assertThat(second.cache()).isEqualTo("hit");
            assertThat(second.text()).isEqualTo(first.text());
            assertThat(second.attempts()).isZero();
            assertThat(provider.calls.get()).isEqualTo(1);
        }
    }

    @Test
    void differentPromptsAreNotShared() {
        TestProvider provider = new TestProvider(0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, provider);

            service.handle(request("one"), null, false);
            ChatService.ChatResult other = service.handle(request("two"), null, false);

            assertThat(other.cache()).isEqualTo("miss");
            assertThat(other.text()).isEqualTo("answer to: two");
            assertThat(provider.calls.get()).isEqualTo(2);
        }
    }

    @Test
    void noCacheFetchesAFreshAnswer() {
        TestProvider provider = new TestProvider(0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, provider);
            service.handle(request("hello"), null, false);

            ChatService.ChatResult fresh = service.handle(request("hello"), null, true);

            assertThat(fresh.cache()).isEqualTo("bypass");
            assertThat(provider.calls.get()).isEqualTo(2);
        }
    }

    @Test
    void cachedAnswersExpire() {
        TestProvider provider = new TestProvider(0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, provider);
            service.handle(request("hello"), null, false);

            nowNanos.addAndGet(61_000L * 1_000_000L); // past the 60 s TTL
            ChatService.ChatResult again = service.handle(request("hello"), null, false);

            assertThat(again.cache()).isEqualTo("miss");
            assertThat(provider.calls.get()).isEqualTo(2);
        }
    }

    @Test
    void failuresAreNotCached() {
        TestProvider provider = new TestProvider(0);
        provider.down.set(true);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, provider);
            assertThatThrownBy(() -> service.handle(request("hello"), null, false))
                    .isInstanceOf(ProviderException.class);

            provider.down.set(false);
            ChatService.ChatResult recovered = service.handle(request("hello"), null, false);

            assertThat(recovered.cache()).isEqualTo("miss");
            assertThat(recovered.text()).isEqualTo("answer to: hello");
        }
    }

    @Test
    void rateLimitsEachClientAndCacheHitsStillCount() {
        TestProvider provider = new TestProvider(0);
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, provider, new RateLimiter(2, 1, nowNanos::get),
                    new ResponseCache(100, 60_000, nowNanos::get));

            service.handle(new ChatRequest("hello", "alice"), null, false);
            service.handle(new ChatRequest("hello", "alice"), null, false); // a cache hit

            assertThatThrownBy(() -> service.handle(new ChatRequest("hello", "alice"), null, false))
                    .isInstanceOf(RateLimitExceededException.class);
            assertThatCode(() -> service.handle(new ChatRequest("hello", "bob"), null, false))
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void identicalConcurrentRequestsMakeOneProviderCall() throws Exception {
        TestProvider provider = new TestProvider(200);
        int callers = 10;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            ChatService service = service(caller, provider);
            CountDownLatch gate = new CountDownLatch(1);
            List<Future<ChatService.ChatResult>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await();
                    return service.handle(request("same prompt"), null, false);
                }));
            }
            gate.countDown();

            int misses = 0;
            for (Future<ChatService.ChatResult> future : futures) {
                ChatService.ChatResult result = future.get();
                assertThat(result.text()).isEqualTo("answer to: same prompt");
                assertThat(result.cache()).isIn("miss", "coalesced", "hit");
                if (result.cache().equals("miss")) {
                    misses++;
                }
            }

            assertThat(provider.calls.get()).isEqualTo(1);
            assertThat(misses).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentRequestsShareAFailureToo() throws Exception {
        TestProvider provider = new TestProvider(200);
        provider.down.set(true);
        int callers = 5;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try (ResilientCaller caller = new ResilientCaller(2000, 1, 1, 10)) {
            ChatService service = service(caller, provider);
            CountDownLatch gate = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await();
                    try {
                        service.handle(request("same prompt"), null, false);
                        return false;
                    } catch (ProviderException e) {
                        return true;
                    }
                }));
            }
            gate.countDown();

            for (Future<Boolean> future : futures) {
                assertThat(future.get()).isTrue();
            }
            assertThat(provider.calls.get()).isLessThanOrEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }
}
