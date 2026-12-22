package com.jyoka.modelmesh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.StreamInterruptedException;
import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Streaming and token usage through the full pipeline (rate limit, cache, gateway). */
class ChatServiceStreamTest {

    private final MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
    private final MockProvider b = new MockProvider("mock-b", 0, 0.0, 0.5);
    private final Metrics metrics = new Metrics();

    ChatServiceStreamTest() {
        a.setChunkDelayMs(0);
        b.setChunkDelayMs(0);
    }

    private ChatService service(ResilientCaller caller, RateLimiter limiter) {
        Router router = new Router(List.of(a, b), "round-robin");
        Gateway gateway = new Gateway(router, caller, new CircuitBreakers(5, 60_000), metrics);
        return new ChatService(limiter, new ResponseCache(100, 60_000), gateway, metrics);
    }

    private static ChatRequest ask(String prompt) {
        return new ChatRequest(prompt, "c");
    }

    @Test
    void aFreshStreamIsAMissAndTheNextIdenticalOneIsAHitSentAsOnePiece() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));
            RecordingSink first = new RecordingSink();
            RecordingSink second = new RecordingSink();

            ChatService.ChatResult miss = service.stream(ask("hello there"), null, false, null, first);
            ChatService.ChatResult hit = service.stream(ask("hello there"), null, false, null, second);

            assertThat(miss.cache()).isEqualTo("miss");
            assertThat(first.deltaCount()).isGreaterThan(2);
            assertThat(hit.cache()).isEqualTo("hit");
            assertThat(second.deltaCount()).isEqualTo(1);
            assertThat(second.text()).isEqualTo(first.text());
            assertThat(hit.usage()).isEqualTo(Usage.NONE);
            assertThat(hit.attempts()).isEqualTo(0);
        }
    }

    @Test
    void aStreamedAnswerFillsTheCacheForNormalRequestsToo() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            service.stream(ask("hello there"), null, false, null, new RecordingSink());
            ChatService.ChatResult normal = service.handle(ask("hello there"), null, false);

            assertThat(normal.cache()).isEqualTo("hit");
        }
    }

    @Test
    void noCacheStreamsFreshAndSaysBypass() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));
            service.stream(ask("hello there"), null, false, null, new RecordingSink());
            RecordingSink sink = new RecordingSink();

            ChatService.ChatResult result = service.stream(ask("hello there"), null, true, null, sink);

            assertThat(result.cache()).isEqualTo("bypass");
            assertThat(sink.deltaCount()).isGreaterThan(2);
            assertThat(result.usage().totalTokens()).isGreaterThan(0L);
        }
    }

    @Test
    void tenantsDoNotShareStreamedAnswers() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            service.stream(ask("hello there"), null, false, "acme", new RecordingSink());
            ChatService.ChatResult other = service.stream(ask("hello there"), null, false, "globex", new RecordingSink());
            ChatService.ChatResult same = service.stream(ask("hello there"), null, false, "acme", new RecordingSink());

            assertThat(other.cache()).isEqualTo("miss");
            assertThat(same.cache()).isEqualTo("hit");
        }
    }

    @Test
    void aRateLimitedStreamFailsBeforeAnythingIsSent() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1, 0.0001));
            service.stream(ask("one"), null, false, "acme", new RecordingSink());
            RecordingSink sink = new RecordingSink();

            assertThatThrownBy(() -> service.stream(ask("two"), null, false, "acme", sink))
                    .isInstanceOf(RateLimitExceededException.class);

            assertThat(sink.started()).isFalse();
            assertThat(metrics.requestsByOutcome()).containsEntry("rate_limited", 1L);
        }
    }

    @Test
    void aProviderFailureBeforeTheFirstPieceThrowsAndIsCounted() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            a.setFailureRate(1.0);
            b.setFailureRate(1.0);
            ChatService service = service(caller, new RateLimiter(1000, 1000));
            RecordingSink sink = new RecordingSink();

            assertThatThrownBy(() -> service.stream(ask("hello"), null, false, null, sink))
                    .isInstanceOf(ProviderException.class);

            assertThat(sink.started()).isFalse();
            assertThat(metrics.requestsByOutcome()).containsEntry("provider_error", 1L);
        }
    }

    @Test
    void aStreamCutAfterItStartedIsCountedAsInterruptedAndNotCached() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            a.setCutStreamAfter(1);
            b.setCutStreamAfter(1);
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            assertThatThrownBy(() -> service.stream(ask("hello there"), null, false, null, new RecordingSink()))
                    .isInstanceOf(StreamInterruptedException.class);

            assertThat(metrics.requestsByOutcome()).containsEntry("stream_interrupted", 1L);
            a.setCutStreamAfter(-1);
            b.setCutStreamAfter(-1);
            ChatService.ChatResult later = service.stream(ask("hello there"), null, false, null, new RecordingSink());
            assertThat(later.cache()).isEqualTo("miss"); // the broken attempt left nothing in the cache
        }
    }

    @Test
    void aFreshAnswerReportsEstimatedTokensAndAHitReportsNone() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            ChatService.ChatResult miss = service.handle(ask("hello"), null, false);
            ChatService.ChatResult hit = service.handle(ask("hello"), null, false);

            assertThat(miss.model()).isEqualTo("mock");
            assertThat(miss.finishReason()).isEqualTo("stop");
            assertThat(miss.usage().estimated()).isTrue();
            assertThat(miss.usage().inputTokens()).isEqualTo(Usage.estimateTokens("hello"));
            assertThat(miss.usage().outputTokens()).isEqualTo(Usage.estimateTokens(miss.text()));
            assertThat(hit.usage()).isEqualTo(Usage.NONE);
            assertThat(hit.model()).isEqualTo("mock");
        }
    }

    @Test
    void tenantTokenUseIsCountedForFreshAnswersOnly() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            service.handle(ask("hello"), null, false, "acme");
            service.handle(ask("hello"), null, false, "acme"); // a hit: no new tokens
            service.stream(ask("hello"), null, false, "acme", new RecordingSink()); // a hit too
            service.stream(ask("other prompt"), null, false, "acme", new RecordingSink());
            service.handle(ask("hello"), null, false, "globex");

            long helloIn = Usage.estimateTokens("hello");
            long otherIn = Usage.estimateTokens("other prompt");
            assertThat(metrics.tokensByTenant().get("acme").get("inputTokens")).isEqualTo(helloIn + otherIn);
            assertThat(metrics.tokensByTenant().get("globex").get("inputTokens")).isEqualTo(helloIn);
        }
    }

    @Test
    void requestsWithNoTenantAreNotCountedPerTenant() {
        try (ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10)) {
            ChatService service = service(caller, new RateLimiter(1000, 1000));

            service.handle(ask("hello"), null, false);

            assertThat(metrics.tokensByTenant()).isEmpty();
        }
    }
}
