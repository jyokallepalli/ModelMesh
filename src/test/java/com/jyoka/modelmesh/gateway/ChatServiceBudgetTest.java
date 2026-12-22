package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.budget.BudgetExceededException;
import com.jyoka.modelmesh.budget.BudgetService;
import com.jyoka.modelmesh.budget.InMemoryBudgetStore;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Budgets inside the request pipeline: who is refused, what is charged, what stays free. */
class ChatServiceBudgetTest {

    private final Metrics metrics = new Metrics();
    private final AtomicInteger providerCalls = new AtomicInteger();
    private ResilientCaller caller;

    @AfterEach
    void close() {
        if (caller != null) {
            caller.close();
        }
    }

    private ChatService service(double defaultUsd, Map<String, Double> limits) {
        caller = new ResilientCaller(1000, 1, 1, 10);
        MockProvider provider = new MockProvider("only", 0, 0.0, 1.0) {
            @Override
            public String chat(ChatRequest request) {
                providerCalls.incrementAndGet();
                return super.chat(request);
            }
        };
        provider.setProfile(new ProviderProfile(Set.of("chat"), 0, 1000.0, 2000.0, 0, Set.of(), 0));
        Gateway gateway = new Gateway(new Router(List.of(provider), "round-robin"), caller,
                new CircuitBreakers(5, 60_000), metrics);
        BudgetService budget = new BudgetService(new InMemoryBudgetStore(), 86_400, defaultUsd, limits, metrics,
                System::currentTimeMillis);
        return new ChatService(new RateLimiter(10_000, 10_000), new ResponseCache(100, 60_000), gateway, metrics, budget);
    }

    private static ChatRequest request(String prompt) {
        return new ChatRequest(prompt, "c");
    }

    private ChatService.ChatResult ask(ChatService chat, String prompt, String tenant) {
        return chat.ask(request(prompt), RouteOptions.of(null).withTenant(tenant), false);
    }

    @Test
    void aTenantIsServedUntilItsBudgetIsUsedThenRefusedWithoutCallingAProvider() {
        // find what one answer costs, then allow a bit more than one
        ChatService probe = service(1000, Map.of());
        double oneAnswer = ask(probe, "prompt number one here", "probe").costUsd();
        assertThat(oneAnswer).isGreaterThan(0);
        providerCalls.set(0);
        ChatService chat = service(oneAnswer * 1.5, Map.of());

        ask(chat, "prompt number one here", "acme");   // spends 1.0 of 1.5
        ask(chat, "prompt number two here", "acme");   // allowed: 1.0 < 1.5, and spends it past the limit
        int before = providerCalls.get();

        assertThatThrownBy(() -> ask(chat, "prompt number three", "acme")).isInstanceOf(BudgetExceededException.class);
        assertThat(providerCalls.get()).isEqualTo(before);
    }

    @Test
    void anotherTenantIsNotAffected() {
        ChatService probe = service(1000, Map.of());
        double oneAnswer = ask(probe, "some words to answer", "probe").costUsd();
        ChatService chat = service(oneAnswer * 0.5, Map.of());
        ask(chat, "some words to answer", "acme");
        assertThatThrownBy(() -> ask(chat, "some other words", "acme")).isInstanceOf(BudgetExceededException.class);

        ChatService.ChatResult other = ask(chat, "some other words", "globex");

        assertThat(other.text()).contains("some other words");
    }

    @Test
    void aCachedAnswerIsStillServedAfterTheBudgetIsUsedBecauseItCostsNothing() {
        ChatService probe = service(1000, Map.of());
        double oneAnswer = ask(probe, "the cached question", "probe").costUsd();
        ChatService chat = service(oneAnswer * 0.5, Map.of());
        ask(chat, "the cached question", "acme"); // fills the cache and uses the budget
        assertThatThrownBy(() -> ask(chat, "a new question here", "acme")).isInstanceOf(BudgetExceededException.class);

        ChatService.ChatResult again = ask(chat, "the cached question", "acme");

        assertThat(again.cache()).isEqualTo("hit");
        assertThat(again.costUsd()).isZero();
    }

    @Test
    void aTenantWithoutALimitAndRequestsWithoutATenantAreNeverRefused() {
        ChatService chat = service(0, Map.of("limited", 0.0000001));

        for (int i = 0; i < 5; i++) {
            ask(chat, "free for all " + i, "unlimited");
            chat.ask(request("no tenant " + i), RouteOptions.of(null), false);
        }
    }

    @Test
    void jobsAreRefusedAtSubmitTimeThroughCheckBudget() {
        ChatService probe = service(1000, Map.of());
        double oneAnswer = ask(probe, "a job prompt", "probe").costUsd();
        ChatService chat = service(oneAnswer * 0.5, Map.of());
        ask(chat, "a job prompt", "acme");

        assertThatThrownBy(() -> chat.checkBudget("acme")).isInstanceOf(BudgetExceededException.class);
        chat.checkBudget("globex");
    }

    @Test
    void aJobRunByAWorkerIsChargedLikeAnyOtherAnswer() {
        ChatService probe = service(1000, Map.of());
        double oneAnswer = ask(probe, "worker prompt", "probe").costUsd();
        ChatService chat = service(oneAnswer * 0.5, Map.of());

        chat.askForJob(request("worker prompt"), RouteOptions.of(null).withTenant("acme"), false);

        assertThatThrownBy(() -> chat.checkBudget("acme")).isInstanceOf(BudgetExceededException.class);
    }

    @Test
    void aRefusedRequestIsCountedAsBudgetExceeded() {
        ChatService probe = service(1000, Map.of());
        double oneAnswer = ask(probe, "counted prompt", "probe").costUsd();
        ChatService chat = service(oneAnswer * 0.5, Map.of());
        ask(chat, "counted prompt", "acme");
        try {
            ask(chat, "another counted prompt", "acme");
        } catch (BudgetExceededException expected) {
            // fine
        }
        StringBuilder sb = new StringBuilder();
        metrics.writePrometheus(sb);

        assertThat(sb.toString()).contains("budget_exceeded").contains("mesh_budget_rejected_total 1");
    }
}
