package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tenant isolation: the cache and the rate limit are per authenticated tenant. */
class TenantChatServiceTest {

    private static ChatService service(ResilientCaller caller, RateLimiter limiter, Metrics metrics) {
        Router router = new Router(List.of(
                new MockProvider("mock-a", 0, 0.0, 1.0),
                new MockProvider("mock-b", 0, 0.0, 0.5)), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000));
        return new ChatService(limiter, new ResponseCache(100, 60_000), gateway, metrics);
    }

    private static ChatService service(ResilientCaller caller, RateLimiter limiter) {
        return service(caller, limiter, new Metrics());
    }

    private static ChatRequest ask(String prompt, String clientId) {
        return new ChatRequest(prompt, clientId);
    }

    @Test
    void theSameTenantAndPromptHitsTheCache() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            ChatService.ChatResult first = service.handle(ask("hello", null), null, false, "acme");
            ChatService.ChatResult second = service.handle(ask("hello", null), null, false, "acme");

            assertThat(first.cache()).isEqualTo("miss");
            assertThat(second.cache()).isEqualTo("hit");
        }
    }

    @Test
    void differentTenantsNeverShareACacheEntry() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            ChatService.ChatResult acmeFirst = service.handle(ask("hello", null), null, false, "acme");
            ChatService.ChatResult globexFirst = service.handle(ask("hello", null), null, false, "globex");
            ChatService.ChatResult acmeAgain = service.handle(ask("hello", null), null, false, "acme");
            ChatService.ChatResult globexAgain = service.handle(ask("hello", null), null, false, "globex");

            assertThat(acmeFirst.cache()).isEqualTo("miss");
            assertThat(globexFirst.cache()).isEqualTo("miss"); // not a hit on acme's answer
            assertThat(acmeAgain.cache()).isEqualTo("hit");
            assertThat(globexAgain.cache()).isEqualTo("hit");
        }
    }

    @Test
    void aTenantNeverReadsTheAnswerCachedWithoutATenant() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            service.handle(ask("hello", null), null, false);
            ChatService.ChatResult tenantAsk = service.handle(ask("hello", null), null, false, "acme");

            assertThat(tenantAsk.cache()).isEqualTo("miss");
        }
    }

    @Test
    void theRateLimitIsPerTenantAndTheBodyClientIdCannotDodgeIt() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            // two requests allowed per tenant, practically no refill during the test
            ChatService service = service(caller, new RateLimiter(2, 0.0001));

            service.handle(ask("one", "client-1"), null, false, "acme");
            service.handle(ask("two", "client-2"), null, false, "acme");

            // a fresh clientId each time does not get a fresh bucket
            assertThatThrownBy(() -> service.handle(ask("three", "client-3"), null, false, "acme"))
                    .isInstanceOf(RateLimitExceededException.class);

            // another tenant has its own bucket
            assertThat(service.handle(ask("one", "client-1"), null, false, "globex").cache()).isEqualTo("miss");
        }
    }

    @Test
    void withoutATenantTheClientIdStillSelectsTheLimit() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(2, 0.0001));

            service.handle(ask("one", "x"), null, false);
            service.handle(ask("two", "x"), null, false);

            assertThatThrownBy(() -> service.handle(ask("three", "x"), null, false))
                    .isInstanceOf(RateLimitExceededException.class);
            assertThat(service.handle(ask("four", "y"), null, false).cache()).isEqualTo("miss");
        }
    }

    @Test
    void tenantRequestsAreCountedIncludingRejectedOnes() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Metrics metrics = new Metrics();
            ChatService service = service(caller, new RateLimiter(2, 0.0001), metrics);

            service.handle(ask("one", null), null, false, "acme");
            service.handle(ask("two", null), null, false, "acme");
            assertThatThrownBy(() -> service.handle(ask("three", null), null, false, "acme"))
                    .isInstanceOf(RateLimitExceededException.class);
            service.handle(ask("one", null), null, false, "globex");

            assertThat(metrics.requestsByTenant()).containsEntry("acme", 3L).containsEntry("globex", 1L);
        }
    }

    @Test
    void requestsWithoutATenantAreNotCountedPerTenant() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            Metrics metrics = new Metrics();
            ChatService service = service(caller, new RateLimiter(1000, 1000), metrics);

            service.handle(ask("one", "c"), null, false);

            assertThat(metrics.requestsByTenant()).isEmpty();
        }
    }
}
