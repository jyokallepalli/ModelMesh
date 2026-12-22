package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.DeadlineExceededException;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.NoCapableProviderException;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Cost figures, the cache and the outcome counters, with capability and deadline options in play. */
class ChatServicePolicyTest {

    private final Metrics metrics = new Metrics();
    // thinker: $2 per million input tokens, $10 per million output; talker is free.
    private final MockProvider thinker = new MockProvider("a-thinker", 0, 0.0, 1.0);
    private final MockProvider talker = new MockProvider("b-talker", 0, 0.0, 0.5);

    ChatServicePolicyTest() {
        thinker.setProfile(new ProviderProfile(Set.of("chat", "reasoning"), 0, 2.0, 10.0, 0, Set.of(), 0));
        talker.setProfile(new ProviderProfile(Set.of("chat"), 0, 0, 0, 0, Set.of(), 0));
        thinker.setChunkDelayMs(0);
        talker.setChunkDelayMs(0);
    }

    private ChatService service(ResilientCaller caller, long defaultDeadlineMs) {
        Router router = new Router(List.of(thinker, talker), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics, 0, defaultDeadlineMs, 0);
        return new ChatService(new RateLimiter(1000, 1000), new ResponseCache(100, 60_000), gateway, metrics);
    }

    private static RouteOptions opts(String require, String tenant) {
        return RouteOptions.fromHeaders(null, require, null, null, tenant);
    }

    private static ChatRequest ask(String prompt) {
        return new ChatRequest(prompt, "c");
    }

    @Test
    void theResultCarriesWhatTheAnswerCostAtTheAnsweringProvidersPrices() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, 0);

            ChatService.ChatResult result = service.ask(ask("price this prompt"), opts("reasoning", null), false);

            assertThat(result.provider()).isEqualTo("a-thinker");
            double expected = (result.usage().inputTokens() * 2.0 + result.usage().outputTokens() * 10.0) / 1_000_000.0;
            assertThat(result.costUsd()).isEqualTo(expected);
            assertThat(result.costUsd()).isGreaterThan(0.0);
        }
    }

    @Test
    void aFreeProviderCostsNothing() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, 0);
            thinker.setProfile(new ProviderProfile(Set.of("chat", "reasoning"), 0, 2.0, 10.0, 5, Set.of(), 0));

            ChatService.ChatResult result = service.ask(ask("free answer"), RouteOptions.of(null), false);

            assertThat(result.provider()).isEqualTo("b-talker");
            assertThat(result.costUsd()).isZero();
        }
    }

    @Test
    void aCacheHitCostsNothingAndTheTenantIsOnlyChargedForFreshAnswers() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, 0);
            RouteOptions options = opts("reasoning", "acme");

            ChatService.ChatResult fresh = service.ask(ask("charge me once"), options, false);
            ChatService.ChatResult hit = service.ask(ask("charge me once"), options, false);

            assertThat(fresh.cache()).isEqualTo("miss");
            assertThat(hit.cache()).isEqualTo("hit");
            assertThat(hit.costUsd()).isZero();
            assertThat(metrics.costByTenant().get("acme")).isEqualTo(Math.round(fresh.costUsd() * 1_000_000) / 1_000_000.0);
        }
    }

    @Test
    void anAnswerIsOnlyReusedForARequestThatNeedsTheSameCapabilities() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, 0);
            // Make the talker the first choice, so the plain request is answered by it.
            thinker.setProfile(new ProviderProfile(Set.of("chat", "reasoning"), 0, 2.0, 10.0, 5, Set.of(), 0));

            ChatService.ChatResult plain = service.ask(ask("same prompt"), RouteOptions.of(null), false);
            ChatService.ChatResult needsReasoning = service.ask(ask("same prompt"), opts("reasoning", null), false);
            ChatService.ChatResult needsReasoningAgain = service.ask(ask("same prompt"), opts("reasoning", null), false);
            ChatService.ChatResult plainAgain = service.ask(ask("same prompt"), RouteOptions.of(null), false);

            assertThat(plain.provider()).isEqualTo("b-talker");
            assertThat(needsReasoning.provider()).isEqualTo("a-thinker");
            assertThat(needsReasoning.cache()).isEqualTo("miss");
            assertThat(needsReasoningAgain.cache()).isEqualTo("hit");
            assertThat(needsReasoningAgain.provider()).isEqualTo("a-thinker");
            assertThat(plainAgain.cache()).isEqualTo("hit");
            assertThat(plainAgain.provider()).isEqualTo("b-talker");
        }
    }

    @Test
    void streamingUsesTheSameOptionsAndReportsCost() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, 0);
            RecordingSink sink = new RecordingSink();

            ChatService.ChatResult result = service.askStreaming(ask("stream with reasoning"), opts("reasoning", "acme"), false, sink);

            assertThat(sink.starts.get(0)).startsWith("a-thinker");
            assertThat(result.costUsd()).isGreaterThan(0.0);
            assertThat(metrics.costByTenant().get("acme")).isGreaterThan(0.0);
        }
    }

    @Test
    void anImpossibleRequestIsCountedUnderItsOwnOutcome() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, 0);

            assertThatThrownBy(() -> service.ask(ask("x"), opts("telepathy", null), false))
                    .isInstanceOf(NoCapableProviderException.class);

            assertThat(metrics.requestsByOutcome()).containsEntry("no_capable_provider", 1L);
        }
    }

    @Test
    void aMissedDeadlineIsCountedAsDeadlineExceededNotAsAPlainTimeout() {
        MockProvider slow = new MockProvider("slow", 400, 0.0, 1.0);
        try (ResilientCaller caller = new ResilientCaller(5000, 1, 1, 10)) {
            Router router = new Router(List.of(slow), "round-robin");
            Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics, 0, 100, 0);
            ChatService service = new ChatService(new RateLimiter(1000, 1000), new ResponseCache(100, 60_000), gateway, metrics);

            assertThatThrownBy(() -> service.ask(ask("too slow"), RouteOptions.of(null), false))
                    .isInstanceOf(DeadlineExceededException.class);

            assertThat(metrics.requestsByOutcome()).containsEntry("deadline_exceeded", 1L);
            assertThat(metrics.requestsByOutcome().containsKey("timeout")).isFalse();
        }
    }

    @Test
    void theOldEntryPointsStillWork() {
        try (ResilientCaller caller = new ResilientCaller(1000, 1, 1, 10)) {
            ChatService service = service(caller, 0);

            ChatService.ChatResult a = service.handle(ask("old way"), null, false);
            ChatService.ChatResult b = service.handle(ask("old way two"), "cost", false, "acme");
            RecordingSink sink = new RecordingSink();
            ChatService.ChatResult c = service.stream(ask("old stream"), null, false, null, sink);

            assertThat(a.text()).contains("old way");
            assertThat(b.provider()).isEqualTo("b-talker");
            assertThat(c.text()).isEqualTo(sink.text());
        }
    }
}
