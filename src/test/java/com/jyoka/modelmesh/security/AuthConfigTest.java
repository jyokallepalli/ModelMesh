package com.jyoka.modelmesh.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.metrics.Metrics;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AuthConfigTest {

    @Test
    void enabledWithNoKeysRefusesToStart() {
        assertThatThrownBy(() -> AuthConfig.create(true, ApiKeyStore.parse(""), Set.of(), new Metrics()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mesh.auth.keys");
    }

    @Test
    void disabledWithNoKeysIsFine() {
        assertThat(AuthConfig.create(false, ApiKeyStore.parse(""), Set.of(), new Metrics())).isNotNull();
    }

    @Test
    void enabledWithKeysStarts() {
        ApiKeyStore store = ApiKeyStore.parse("acme:user:" + ApiKeyStore.hash("k"));

        assertThat(AuthConfig.create(true, store, Set.of("/metrics"), new Metrics())).isNotNull();
    }

    @Test
    void parsesThePublicPathList() {
        assertThat(AuthConfig.parsePaths("/metrics, /health ,,")).containsExactly("/metrics", "/health");
        assertThat(AuthConfig.parsePaths("")).isEmpty();
        assertThat(AuthConfig.parsePaths(null)).isEmpty();
    }

    @Test
    void aPublicPathMustStartWithASlash() {
        assertThatThrownBy(() -> AuthConfig.parsePaths("metrics"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'/'");
    }

    @Test
    void theKeyStoreBeanReadsTheConfigString() {
        ApiKeyStore store = new AuthConfig().apiKeyStore("acme:user:" + ApiKeyStore.hash("k"));

        assertThat(store.authenticate("k")).contains(new Caller("acme", Role.USER));
    }
}
