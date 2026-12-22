package com.jyoka.modelmesh.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Which providers may serve a request, and in which order, given capabilities and policies. */
class RouterPolicyTest {

    private static MockProvider mock(String name, double cost, ProviderProfile profile) {
        MockProvider p = new MockProvider(name, 0, 0.0, cost);
        p.setProfile(profile);
        return p;
    }

    private static ProviderProfile profile(String caps, int maxInput, double in, double out, int priority,
                                           String tenants, int maxConcurrent) {
        return new ProviderProfile(ProviderProfile.parseSet(caps), maxInput, in, out, priority,
                ProviderProfile.parseSet(tenants), maxConcurrent);
    }

    private final MockProvider fast = mock("fast", 1.0, profile("chat,fast,reasoning", 4000, 3.0, 15.0, 0, "", 0));
    private final MockProvider cheap = mock("cheap", 0.5, profile("chat,cheap,long-context", 0, 0.5, 2.5, 0, "", 0));

    private Router router(Provider... providers) {
        return new Router(List.of(providers), "round-robin", 256);
    }

    private static RouteOptions opts(String routeBy, String require, String budget, String tenant) {
        return RouteOptions.fromHeaders(routeBy, require, budget, null, tenant);
    }

    private static List<String> names(List<Provider> providers) {
        return providers.stream().map(Provider::name).toList();
    }

    // ---- capabilities -----------------------------------------------------------------------

    @Test
    void aRequiredCapabilityLeavesOnlyProvidersThatHaveIt() {
        Router router = router(fast, cheap);

        assertThat(names(router.candidates(opts(null, "reasoning", null, null), 10))).containsExactly("fast");
        assertThat(names(router.candidates(opts(null, "long-context", null, null), 10))).containsExactly("cheap");
        assertThat(names(router.candidates(opts(null, "chat", null, null), 10))).containsOnly("fast", "cheap");
    }

    @Test
    void capabilityNamesAreCaseInsensitive() {
        assertThat(names(router(fast, cheap).candidates(opts(null, "REASONING", null, null), 10))).containsExactly("fast");
    }

    @Test
    void whenNobodyHasAllTheCapabilitiesTheErrorSaysWhatEachProviderLacks() {
        Router router = router(fast, cheap);

        assertThatThrownBy(() -> router.candidates(opts(null, "reasoning,long-context", null, null), 10))
                .isInstanceOf(NoCapableProviderException.class)
                .hasMessageContaining("cheap lacks reasoning")
                .hasMessageContaining("fast lacks long-context");
    }

    @Test
    void anUnknownCapabilityMatchesNobody() {
        assertThatThrownBy(() -> router(fast, cheap).candidates(opts(null, "telepathy", null, null), 10))
                .isInstanceOf(NoCapableProviderException.class).hasMessageContaining("telepathy");
    }

    // ---- context window ---------------------------------------------------------------------

    @Test
    void aPromptLongerThanAProvidersWindowSendsItElsewhere() {
        Router router = router(fast, cheap);

        assertThat(names(router.candidates(RouteOptions.of(null), 4000))).containsOnly("fast", "cheap");
        assertThat(names(router.candidates(RouteOptions.of(null), 4001))).containsExactly("cheap");
    }

    @Test
    void ifEveryWindowIsTooSmallTheMessageSaysSo() {
        Router router = router(mock("small", 1, profile("chat", 100, 0, 0, 0, "", 0)));

        assertThatThrownBy(() -> router.candidates(RouteOptions.of(null), 500))
                .isInstanceOf(NoCapableProviderException.class)
                .hasMessageContaining("small takes at most 100 tokens")
                .hasMessageContaining("about 500");
    }

    // ---- cost -------------------------------------------------------------------------------

    @Test
    void costRoutingPicksTheCheapestEstimatedDollarsNotTheCostField() {
        // "pricey" has the lower relative cost field but the higher token prices: dollars win.
        MockProvider pricey = mock("pricey", 0.1, profile("chat", 0, 10.0, 30.0, 0, "", 0));
        MockProvider frugal = mock("frugal", 9.0, profile("chat", 0, 0.1, 0.3, 0, "", 0));

        assertThat(router(pricey, frugal).candidates(opts("cost", null, null, null), 1000).get(0).name())
                .isEqualTo("frugal");
    }

    @Test
    void withNoPricesCostRoutingFallsBackToTheRelativeCostField() {
        MockProvider a = mock("a", 2.0, ProviderProfile.DEFAULT);
        MockProvider b = mock("b", 0.5, ProviderProfile.DEFAULT);

        assertThat(router(a, b).candidates(opts("cost", null, null, null), 1000).get(0).name()).isEqualTo("b");
    }

    @Test
    void theEstimateIsThePromptPlusTheAssumedAnswerLength() {
        Router router = router(fast);

        // 1000 input tokens at $3/M plus 256 assumed output tokens at $15/M
        assertThat(router.estimateCostUsd(fast, 1000)).isEqualTo((1000 * 3.0 + 256 * 15.0) / 1_000_000.0);
        assertThat(router.assumedOutputTokens()).isEqualTo(256);
    }

    @Test
    void aBudgetExcludesProvidersThatWouldCostMore() {
        Router router = router(fast, cheap);
        // fast: (1000*3 + 256*15)/1e6 = 0.006840 ; cheap: (1000*0.5 + 256*2.5)/1e6 = 0.001140
        assertThat(names(router.candidates(opts(null, null, "0.002", null), 1000))).containsExactly("cheap");
        assertThat(names(router.candidates(opts(null, null, "0.01", null), 1000))).containsOnly("fast", "cheap");
    }

    @Test
    void aBudgetNobodyCanMeetIsAnErrorThatShowsTheEstimates() {
        assertThatThrownBy(() -> router(fast, cheap).candidates(opts(null, null, "0.000001", null), 1000))
                .isInstanceOf(NoCapableProviderException.class)
                .hasMessageContaining("over the budget of $0.000001")
                .hasMessageContaining("fast would cost about $0.006840");
    }

    @Test
    void freeProvidersAlwaysFitABudget() {
        Router router = router(mock("free", 1, ProviderProfile.DEFAULT));

        assertThat(names(router.candidates(opts(null, null, "0.000001", null), 100000))).containsExactly("free");
    }

    // ---- priority, tenants, switches --------------------------------------------------------

    @Test
    void aLowerPriorityNumberWinsFirstPlaceWhateverTheStrategySays() {
        MockProvider primary = mock("primary", 9.0, profile("chat", 0, 0, 0, 0, "", 0));
        MockProvider backup = mock("backup", 0.1, profile("chat", 0, 0, 0, 1, "", 0));
        Router router = router(primary, backup);

        for (String strategy : new String[] {null, "cost", "latency"}) {
            assertThat(names(router.candidates(opts(strategy, null, null, null), 10))).containsExactly("primary", "backup");
        }
    }

    @Test
    void equalPrioritiesStillShareLoadByTheStrategy() {
        MockProvider a = mock("a", 1, profile("chat", 0, 0, 0, 5, "", 0));
        MockProvider b = mock("b", 1, profile("chat", 0, 0, 0, 5, "", 0));
        Router router = router(a, b);

        assertThat(router.candidates(RouteOptions.of(null), 10).get(0).name()).isEqualTo("a");
        assertThat(router.candidates(RouteOptions.of(null), 10).get(0).name()).isEqualTo("b");
        assertThat(router.candidates(RouteOptions.of(null), 10).get(0).name()).isEqualTo("a");
    }

    @Test
    void roundRobinOnlyRotatesThroughTheEligibleProviders() {
        MockProvider c = mock("c", 1, profile("chat,reasoning", 0, 0, 0, 0, "", 0));
        Router router = router(fast, cheap, c);

        RouteOptions needsReasoning = opts(null, "reasoning", null, null);
        assertThat(router.candidates(needsReasoning, 10).get(0).name()).isEqualTo("c");
        assertThat(router.candidates(needsReasoning, 10).get(0).name()).isEqualTo("fast");
        assertThat(router.candidates(needsReasoning, 10).get(0).name()).isEqualTo("c");
    }

    @Test
    void fallbacksAreOrderedByPriorityThenSpeed() {
        MockProvider a = mock("a", 1, profile("chat", 0, 0, 0, 0, "", 0));
        MockProvider slow = mock("slow", 1, profile("chat", 0, 0, 0, 1, "", 0));
        MockProvider quick = mock("quick", 1, profile("chat", 0, 0, 0, 1, "", 0));
        MockProvider last = mock("last", 1, profile("chat", 0, 0, 0, 2, "", 0));
        Router router = router(a, slow, quick, last);
        router.recordLatency("slow", 500);
        router.recordLatency("quick", 10);
        router.recordLatency("last", 1);

        assertThat(names(router.candidates(RouteOptions.of(null), 10))).containsExactly("a", "quick", "slow", "last");
    }

    @Test
    void aProviderRestrictedToTenantsIsHiddenFromOthers() {
        MockProvider premium = mock("premium", 1, profile("chat", 0, 0, 0, 0, "acme", 0));
        Router router = router(premium, cheap);

        assertThat(names(router.candidates(RouteOptions.of(null).withTenant("acme"), 10))).containsOnly("premium", "cheap");
        assertThat(names(router.candidates(RouteOptions.of(null).withTenant("other"), 10))).containsExactly("cheap");
        assertThat(names(router.candidates(RouteOptions.of(null), 10))).containsExactly("cheap");
    }

    @Test
    void ifOnlyRestrictedProvidersExistOthersGetAClearError() {
        Router router = router(mock("premium", 1, profile("chat", 0, 0, 0, 0, "acme", 0)));

        assertThatThrownBy(() -> router.candidates(RouteOptions.of(null).withTenant("other"), 10))
                .isInstanceOf(NoCapableProviderException.class)
                .hasMessageContaining("premium is not open to this tenant");
    }

    @Test
    void aSwitchedOffProviderGetsNoNewRequestsUntilSwitchedBackOn() {
        Router router = router(fast, cheap);

        assertThat(router.setEnabled("fast", false)).isTrue();
        assertThat(router.isEnabled("fast")).isFalse();
        assertThat(names(router.candidates(RouteOptions.of(null), 10))).containsExactly("cheap");
        assertThat(router.setEnabled("fast", true)).isTrue();
        assertThat(names(router.candidates(RouteOptions.of(null), 10))).containsOnly("fast", "cheap");
    }

    @Test
    void switchingEveryProviderOffIsAClearError() {
        Router router = router(fast, cheap);
        router.setEnabled("fast", false);
        router.setEnabled("cheap", false);

        assertThatThrownBy(() -> router.candidates(RouteOptions.of(null), 10))
                .isInstanceOf(NoCapableProviderException.class)
                .hasMessageContaining("fast is switched off")
                .hasMessageContaining("cheap is switched off");
    }

    @Test
    void anUnknownProviderCannotBeSwitched() {
        assertThat(router(fast).setEnabled("nope", false)).isFalse();
        assertThat(router(fast).provider("nope")).isNull();
        assertThat(router(fast).provider("fast")).isSameAs(fast);
    }

    @Test
    void theOldEntryPointsStillBehaveAsBefore() {
        Router router = router(fast, cheap);

        assertThat(router.choose("cost").name()).isEqualTo("cheap");
        assertThat(names(router.candidates("cost"))).containsExactly("cheap", "fast");
        assertThat(router.providers()).hasSize(2);
        assertThat(Set.copyOf(names(router.providers()))).containsOnly("fast", "cheap");
    }
}
