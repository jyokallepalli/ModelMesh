package com.jyoka.modelmesh.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.Completion;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.routing.Router;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ExperimentsTest {

    private final Metrics metrics = new Metrics();
    private final MockProvider a = new MockProvider("a-stable", 0, 0.0, 1.0);
    private final MockProvider b = new MockProvider("b-new", 0, 0.0, 1.0);
    private final Router router = new Router(List.of(a, b), "round-robin");
    private Experiments experiments = new Experiments(router, metrics);

    @AfterEach
    void close() {
        experiments.close();
    }

    private String prometheus() {
        StringBuilder sb = new StringBuilder();
        metrics.writePrometheus(sb);
        return sb.toString();
    }

    private void waitFor(String text) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && !prometheus().contains(text)) {
            Thread.sleep(10);
        }
        assertThat(prometheus()).contains(text);
    }

    @Test
    void theBucketOfARequestNeverChanges() {
        double first = Experiments.bucket("canary", "acme", "same prompt");

        assertThat(Experiments.bucket("canary", "acme", "same prompt")).isEqualTo(first);
        assertThat(first >= 0.0 && first < 100.0).isTrue();
    }

    @Test
    void theBucketsAreSpreadEvenly() {
        int under10 = 0;
        int n = 20_000;
        for (int i = 0; i < n; i++) {
            if (Experiments.bucket("canary", "acme", "budget test " + i) < 10) {
                under10++;
            }
        }

        assertThat(under10).isBetween((int) (n * 0.09), (int) (n * 0.11));
    }

    @Test
    void theCanaryAndTheShadowPickDifferentRequests() {
        int both = 0;
        int canary = 0;
        for (int i = 0; i < 20_000; i++) {
            boolean c = Experiments.bucket("canary", null, "p" + i) < 20;
            boolean s = Experiments.bucket("shadow", null, "p" + i) < 20;
            canary += c ? 1 : 0;
            both += c && s ? 1 : 0;
        }

        // independent salts: about 20% of the canaried requests are also shadowed, not all of them
        assertThat(both).isLessThan((int) (canary * 0.3));
    }

    @Test
    void withoutACanaryTheOrderIsUntouched() {
        List<Provider> order = List.of(a, b);

        assertThat(experiments.applyCanary(order, "acme", "hello")).isEqualTo(order);
    }

    @Test
    void theCanaryGoesFirstForItsShareAndTheOthersKeepTheirOrder() {
        experiments.setCanary("b-new", 25);
        List<Provider> order = List.of(a, b);
        int canaried = 0;
        int n = 8000;
        for (int i = 0; i < n; i++) {
            List<Provider> result = experiments.applyCanary(order, "acme", "prompt " + i);
            if (result.get(0) == b) {
                canaried++;
                assertThat(result).isEqualTo(List.of(b, a));
            } else {
                assertThat(result).isEqualTo(order);
            }
        }

        assertThat(canaried).isBetween((int) (n * 0.22), (int) (n * 0.28));
        assertThat(prometheus()).contains("mesh_canary_requests_total{provider=\"b-new\"} " + canaried);
    }

    @Test
    void oneHundredPercentCanariesEverything() {
        experiments.setCanary("b-new", 100);

        for (int i = 0; i < 200; i++) {
            assertThat(experiments.applyCanary(List.of(a, b), null, "p" + i).get(0)).isSameAs(b);
        }
    }

    @Test
    void aCanaryThatIsNotACandidateForThisRequestIsLeftOut() {
        experiments.setCanary("b-new", 100);
        List<Provider> onlyA = List.of(a, new MockProvider("c-other", 0, 0.0, 1.0));

        assertThat(experiments.applyCanary(onlyA, null, "x")).isEqualTo(onlyA);
        assertThat(experiments.applyCanary(List.of(a), null, "x")).isEqualTo(List.of(a));
    }

    @Test
    void theSameRequestAlwaysGetsTheSameVariant() {
        experiments.setCanary("b-new", 50);
        for (int i = 0; i < 100; i++) {
            Provider first = experiments.applyCanary(List.of(a, b), "acme", "p" + i).get(0);
            for (int again = 0; again < 3; again++) {
                assertThat(experiments.applyCanary(List.of(a, b), "acme", "p" + i).get(0)).isSameAs(first);
            }
        }
    }

    @Test
    void settingsAreValidated() {
        assertThatThrownBy(() -> experiments.setCanary("nope", 10)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nope");
        assertThatThrownBy(() -> experiments.setShadow("b-new", 101)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> experiments.setShadow("b-new", -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> experiments.setShadow("b-new", Double.NaN)).isInstanceOf(IllegalArgumentException.class);

        experiments.setCanary("b-new", 10);
        assertThat(experiments.canary().active()).isTrue();
        experiments.setCanary("b-new", 0);
        assertThat(experiments.canary().active()).isFalse();
        experiments.setCanary("", 50);
        assertThat(experiments.canary().active()).isFalse();
    }

    @Test
    void aShadowCallIsMadeInTheBackgroundAndCountedWithItsComparison() throws Exception {
        experiments.setShadow("b-new", 100);
        ChatRequest request = new ChatRequest("compare me", "c");

        experiments.maybeShadow(request, "acme", Set.of(), "a-stable", "[a-stable] echo: compare me",
                new Usage(4, 8, true), 40, 0.0001);

        waitFor("mesh_shadow_requests_total{provider=\"b-new\",result=\"different\"} 1");
        String text = prometheus();
        assertThat(text).contains("mesh_shadow_sum{provider=\"b-new\",what=\"primary_latency_ms\"} 40");
        assertThat(text).contains("what=\"primary_output_tokens\"} 8");
        assertThat(text).contains("what=\"output_tokens\"}");
    }

    @Test
    void anIdenticalAnswerIsCountedAsSame() throws Exception {
        MockProvider twin = new MockProvider("b-new", 0, 0.0, 1.0) {
            @Override
            public String chat(ChatRequest request) {
                return "same text";
            }
        };
        experiments.close();
        experiments = new Experiments(new Router(List.of(a, twin), "round-robin"), metrics);
        experiments.setShadow("b-new", 100);

        experiments.maybeShadow(new ChatRequest("q", "c"), null, Set.of(), "a-stable", "same text", Usage.NONE, 1, 0);

        waitFor("result=\"same\"} 1");
    }

    @Test
    void aFailingShadowIsCountedAndNobodyIsTold() throws Exception {
        b.setFailureRate(1.0);
        experiments.setShadow("b-new", 100);

        experiments.maybeShadow(new ChatRequest("q", "c"), null, Set.of(), "a-stable", "x", Usage.NONE, 1, 0);

        waitFor("mesh_shadow_requests_total{provider=\"b-new\",result=\"error\"} 1");
    }

    @Test
    void theProviderThatAlreadyAnsweredIsNotShadowedAgainstItself() throws Exception {
        experiments.setShadow("b-new", 100);

        experiments.maybeShadow(new ChatRequest("q", "c"), null, Set.of(), "b-new", "x", Usage.NONE, 1, 0);
        Thread.sleep(100);

        assertThat(prometheus()).doesNotContain("mesh_shadow");
    }

    @Test
    void onlyTheChosenShareIsShadowed() throws Exception {
        experiments.setShadow("b-new", 10);
        int n = 3000;
        for (int i = 0; i < n; i++) {
            experiments.maybeShadow(new ChatRequest("p" + i, "c"), null, Set.of(), "a-stable", "x", Usage.NONE, 1, 0);
        }
        Thread.sleep(500);

        String text = prometheus();
        int total = 0;
        for (String r : new String[] {"same", "different", "error", "dropped"}) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("mesh_shadow_requests_total\\{provider=\"b-new\",result=\"" + r + "\"\\} (\\d+)").matcher(text);
            if (m.find()) {
                total += Integer.parseInt(m.group(1));
            }
        }
        assertThat(total).isBetween((int) (n * 0.07), (int) (n * 0.13));
    }

    @Test
    void aShadowProviderThatMayNotServeThisTenantOrCapabilityIsNotUsed() throws Exception {
        b.setProfile(new ProviderProfile(Set.of("chat"), 0, 1.0, 2.0, 0, Set.of("globex"), 0));
        experiments.setShadow("b-new", 100);

        experiments.maybeShadow(new ChatRequest("q", "c"), "acme", Set.of(), "a-stable", "x", Usage.NONE, 1, 0);
        experiments.maybeShadow(new ChatRequest("q", "c"), null, Set.of(), "a-stable", "x", Usage.NONE, 1, 0);
        b.setProfile(new ProviderProfile(Set.of("chat"), 0, 1.0, 2.0, 0, Set.of(), 0));
        experiments.maybeShadow(new ChatRequest("q", "c"), "acme", Set.of("reasoning"), "a-stable", "x", Usage.NONE, 1, 0);
        Thread.sleep(100);

        assertThat(prometheus()).doesNotContain("mesh_shadow");
    }

    @Test
    void aSlowShadowProviderFillsItsPoolAndTheExtrasAreDroppedNotQueuedForever() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        MockProvider slow = new MockProvider("b-new", 0, 0.0, 1.0) {
            @Override
            public String chat(ChatRequest request) {
                started.incrementAndGet();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "late";
            }
        };
        experiments.close();
        experiments = new Experiments(new Router(List.of(a, slow), "round-robin"), metrics, 2, 3);
        experiments.setShadow("b-new", 100);
        long begin = System.currentTimeMillis();

        for (int i = 0; i < 20; i++) {
            experiments.maybeShadow(new ChatRequest("p" + i, "c"), null, Set.of(), "a-stable", "x", Usage.NONE, 1, 0);
        }
        long took = System.currentTimeMillis() - begin;
        release.countDown();

        assertThat(took).isLessThan(1000); // the callers were never held up
        waitFor("result=\"dropped\"} 15"); // 2 running + 3 queued, the other 15 dropped
        List<Integer> unused = new ArrayList<>();
        assertThat(unused).isEmpty();
    }
}
