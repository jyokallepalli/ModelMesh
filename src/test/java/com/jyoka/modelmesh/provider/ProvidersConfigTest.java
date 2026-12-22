package com.jyoka.modelmesh.provider;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** The policy settings of a provider, read from properties. */
class ProvidersConfigTest {

    @Test
    void withNoSettingsTheDefaultsApply() {
        ProviderProfile p = ProvidersConfig.profile(new MockEnvironment(), "mesh.providers.a.",
                "chat,fast,reasoning", 4000, 3.0, 15.0);

        assertThat(p.capabilities()).containsOnly("chat", "fast", "reasoning");
        assertThat(p.maxInputTokens()).isEqualTo(4000);
        assertThat(p.inputUsdPerMtok()).isEqualTo(3.0);
        assertThat(p.outputUsdPerMtok()).isEqualTo(15.0);
        assertThat(p.priority()).isZero();
        assertThat(p.tenants()).isEmpty();
        assertThat(p.maxConcurrent()).isZero();
    }

    @Test
    void everySettingCanBeOverridden() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("mesh.providers.a.capabilities", "Chat, Vision")
                .withProperty("mesh.providers.a.max-input-tokens", "100")
                .withProperty("mesh.providers.a.input-usd-per-mtok", "1.5")
                .withProperty("mesh.providers.a.output-usd-per-mtok", "7.5")
                .withProperty("mesh.providers.a.priority", "2")
                .withProperty("mesh.providers.a.tenants", " acme , ops ")
                .withProperty("mesh.providers.a.max-concurrent", "8");

        ProviderProfile p = ProvidersConfig.profile(env, "mesh.providers.a.", "chat", 0, 0, 0);

        assertThat(p.capabilities()).containsOnly("chat", "vision");
        assertThat(p.maxInputTokens()).isEqualTo(100);
        assertThat(p.inputUsdPerMtok()).isEqualTo(1.5);
        assertThat(p.outputUsdPerMtok()).isEqualTo(7.5);
        assertThat(p.priority()).isEqualTo(2);
        assertThat(p.tenants()).containsOnly("acme", "ops");
        assertThat(p.maxConcurrent()).isEqualTo(8);
    }

    @Test
    void theBeansUseTheirOwnPrefixAndCarryTheProfile() {
        MockEnvironment env = new MockEnvironment().withProperty("mesh.providers.b.priority", "3");
        ProvidersConfig config = new ProvidersConfig();

        MockProvider a = (MockProvider) config.mockA(env, "mock-a", 50, 0.0, 1.0);
        MockProvider b = (MockProvider) config.mockB(env, "mock-b", 120, 0.0, 0.5);

        assertThat(a.profile().capabilities()).contains("reasoning");
        assertThat(a.profile().priority()).isZero();
        assertThat(b.profile().capabilities()).contains("long-context");
        assertThat(b.profile().priority()).isEqualTo(3);
        assertThat(a.profile().maxInputTokens()).isEqualTo(4000);
        assertThat(b.profile().maxInputTokens()).isZero();
    }
}
