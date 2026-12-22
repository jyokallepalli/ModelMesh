package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class ProviderProfileTest {

    @Test
    void parseSetTrimsLowercasesAndDropsBlanks() {
        assertThat(ProviderProfile.parseSet(" Reasoning, LONG-context ,, chat ")).containsExactly("reasoning", "long-context", "chat");
        assertThat(ProviderProfile.parseSet(null)).isEmpty();
        assertThat(ProviderProfile.parseSet("")).isEmpty();
    }

    @Test
    void capabilitiesAreNormalizedAndCheckedCaseInsensitively() {
        ProviderProfile profile = new ProviderProfile(Set.of("Chat", "Reasoning"), 0, 0, 0, 0, Set.of(), 0);

        assertThat(profile.hasAll(Set.of("reasoning"))).isTrue();
        assertThat(profile.hasAll(Set.of("REASONING", "chat"))).isTrue();
        assertThat(profile.hasAll(Set.of())).isTrue();
        assertThat(profile.hasAll(Set.of("vision"))).isFalse();
        assertThat(profile.missing(Set.of("chat", "vision", "audio"))).containsOnly("vision", "audio");
    }

    @Test
    void anEmptyTenantListMeansEveryoneAndANonEmptyOneMeansOnlyThose() {
        ProviderProfile open = ProviderProfile.DEFAULT;
        ProviderProfile restricted = new ProviderProfile(Set.of("chat"), 0, 0, 0, 0, Set.of("acme"), 0);

        assertThat(open.allows("anyone")).isTrue();
        assertThat(open.allows(null)).isTrue();
        assertThat(restricted.allows("acme")).isTrue();
        assertThat(restricted.allows("other")).isFalse();
        assertThat(restricted.allows(null)).isFalse();
    }

    @Test
    void costIsTokensTimesPricePerMillion() {
        ProviderProfile profile = new ProviderProfile(Set.of("chat"), 0, 3.0, 15.0, 0, Set.of(), 0);

        assertThat(profile.costUsd(1_000_000, 0)).isEqualTo(3.0);
        assertThat(profile.costUsd(0, 1_000_000)).isEqualTo(15.0);
        assertThat(profile.costUsd(2000, 500)).isEqualTo(0.0135);
        assertThat(profile.costUsd(new Usage(2000, 500, false))).isEqualTo(0.0135);
        assertThat(profile.costUsd(Usage.NONE)).isZero();
        assertThat(profile.costUsd((Usage) null)).isZero();
    }

    @Test
    void negativeNumbersAreClampedToZero() {
        ProviderProfile profile = new ProviderProfile(Set.of("chat"), -5, -1, -2, 0, Set.of(), -3);

        assertThat(profile.maxInputTokens()).isZero();
        assertThat(profile.maxConcurrent()).isZero();
        assertThat(profile.costUsd(1000, 1000)).isZero();
    }

    @Test
    void theDefaultProfileCanDoChatAndNothingIsLimited() {
        assertThat(ProviderProfile.DEFAULT.hasAll(Set.of("chat"))).isTrue();
        assertThat(ProviderProfile.DEFAULT.maxInputTokens()).isZero();
        assertThat(ProviderProfile.DEFAULT.maxConcurrent()).isZero();
    }
}
