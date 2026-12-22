package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.idempotency.IdempotencyInProgressException;
import com.jyoka.modelmesh.idempotency.IdempotencyMismatchException;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.idempotency.InMemoryIdempotencyStore;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.InvalidRequestException;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/** Idempotency-Key on POST /v1/chat. */
class ChatControllerIdempotencyTest {

    private final AtomicInteger providerCalls = new AtomicInteger();
    private final MockProvider provider = new MockProvider("only", 0, 0.0, 1.0) {
        @Override
        public String chat(ChatRequest request) {
            providerCalls.incrementAndGet();
            return super.chat(request);
        }
    };
    private final Metrics metrics = new Metrics();

    private ChatController controller(ResilientCaller caller) {
        Router router = new Router(List.of(provider), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
        ChatService service = new ChatService(new RateLimiter(1000, 1000), new ResponseCache(100, 60_000), gateway,
                metrics);
        return new ChatController(service,
                new IdempotencyService(new InMemoryIdempotencyStore(100), 60_000, 5_000, metrics));
    }

    private static Caller user(String tenant) {
        return new Caller(tenant, Role.USER);
    }

    private static ChatRequest ask(String prompt) {
        return new ChatRequest(prompt, "c");
    }

    @Test
    void aRepeatWithTheSameKeyReturnsTheFirstAnswerWithoutCallingTheProviderAgain() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);
            MockHttpServletResponse firstHeaders = new MockHttpServletResponse();
            MockHttpServletResponse secondHeaders = new MockHttpServletResponse();

            ChatResponse first = controller.chat(ask("once only"), null, "no-cache", null, null, null, user("acme"),
                    "key-1", firstHeaders);
            ChatResponse second = controller.chat(ask("once only"), null, "no-cache", null, null, null, user("acme"),
                    "key-1", secondHeaders);

            assertThat(providerCalls.get()).isEqualTo(1);
            assertThat(second).isEqualTo(first);
            assertThat(firstHeaders.getHeader("Idempotent-Replay")).isNull();
            assertThat(secondHeaders.getHeader("Idempotent-Replay")).isEqualTo("true");
        }
    }

    @Test
    void withoutAKeyEveryCallRunsAsBefore() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            controller.chat(ask("no key"), null, "no-cache", null, null, null, user("acme"), null,
                    new MockHttpServletResponse());
            controller.chat(ask("no key"), null, "no-cache", null, null, null, user("acme"), null,
                    new MockHttpServletResponse());

            assertThat(providerCalls.get()).isEqualTo(2);
        }
    }

    @Test
    void theSameKeyWithADifferentPromptOrHeaderIsRefused() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);
            controller.chat(ask("first"), null, null, null, null, null, user("acme"), "k", new MockHttpServletResponse());

            assertThatThrownBy(() -> controller.chat(ask("second"), null, null, null, null, null, user("acme"), "k",
                    new MockHttpServletResponse())).isInstanceOf(IdempotencyMismatchException.class);
            assertThatThrownBy(() -> controller.chat(ask("first"), "cost", null, null, null, null, user("acme"), "k",
                    new MockHttpServletResponse())).isInstanceOf(IdempotencyMismatchException.class);
            assertThat(providerCalls.get()).isEqualTo(1);
        }
    }

    @Test
    void afterAFailureTheSameKeyAndRequestRunsAgain() {
        // the provider fails once, then works: the failed run must not leave the key blocked
        AtomicInteger calls = new AtomicInteger();
        MockProvider flaky = new MockProvider("flaky", 0, 0.0, 1.0) {
            @Override
            public String chat(ChatRequest request) {
                if (calls.incrementAndGet() == 1) {
                    throw new com.jyoka.modelmesh.provider.ProviderException("first call fails");
                }
                return super.chat(request);
            }
        };
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            Router router = new Router(List.of(flaky), "round-robin");
            Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
            ChatController controller = new ChatController(
                    new ChatService(new RateLimiter(1000, 1000), new ResponseCache(100, 60_000), gateway, metrics),
                    new IdempotencyService(new InMemoryIdempotencyStore(100), 60_000, 5_000, metrics));
            assertThatThrownBy(() -> controller.chat(ask("retry me"), null, null, null, null, null, user("acme"), "k",
                    new MockHttpServletResponse())).isInstanceOf(RuntimeException.class);

            ChatResponse ok = controller.chat(ask("retry me"), null, null, null, null, null, user("acme"), "k",
                    new MockHttpServletResponse());

            assertThat(ok.text()).contains("retry me");
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    @Test
    void keysAreKeptApartPerTenant() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            controller.chat(ask("shared key"), null, "no-cache", null, null, null, user("acme"), "k",
                    new MockHttpServletResponse());
            MockHttpServletResponse other = new MockHttpServletResponse();
            controller.chat(ask("shared key"), null, "no-cache", null, null, null, user("globex"), "k", other);

            assertThat(providerCalls.get()).isEqualTo(2);
            assertThat(other.getHeader("Idempotent-Replay")).isNull();
        }
    }

    @Test
    void aBadKeyIsA400BeforeAnythingRuns() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatController controller = controller(caller);

            assertThatThrownBy(() -> controller.chat(ask("x"), null, null, null, null, null, user("acme"),
                    "bad key!", new MockHttpServletResponse())).isInstanceOf(InvalidRequestException.class);
            assertThat(providerCalls.get()).isZero();
        }
    }

    @Test
    void theErrorsMapToTheDocumentedStatuses() {
        assertThat(ApiExceptionHandler.describe(new IdempotencyInProgressException()).status()).isEqualTo(409);
        assertThat(ApiExceptionHandler.describe(new IdempotencyInProgressException()).retryAfterSeconds()).isEqualTo(1);
        assertThat(ApiExceptionHandler.describe(new IdempotencyInProgressException()).code())
                .isEqualTo("idempotency_in_progress");
        assertThat(ApiExceptionHandler.describe(new IdempotencyMismatchException()).status()).isEqualTo(422);
        assertThat(ApiExceptionHandler.describe(new IdempotencyMismatchException()).code())
                .isEqualTo("idempotency_key_reused");
        var conflict = new ApiExceptionHandler().idempotencyInProgress(new IdempotencyInProgressException());
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }
}
