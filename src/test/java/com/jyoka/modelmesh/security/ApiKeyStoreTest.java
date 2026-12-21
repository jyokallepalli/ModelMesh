package com.jyoka.modelmesh.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class ApiKeyStoreTest {

    private static final String USER_KEY = "user-key-123";
    private static final String ADMIN_KEY = "admin-key-456";

    private static String config() {
        return "acme:user:" + ApiKeyStore.hash(USER_KEY) + ", ops:ADMIN:" + ApiKeyStore.hash(ADMIN_KEY);
    }

    @Test
    void hashIsPlainSha256Hex() {
        // the well-known SHA-256 of "abc"; tools/NewKey.java prints the same kind of hash
        assertThat(ApiKeyStore.hash("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void theDemoKeysInTheReadmeMatchTheirHashes() {
        assertThat(ApiKeyStore.hash("demo-user-key"))
                .isEqualTo("c508c5bec6c75b75d0e4cce778a48f4bb251ced08f574dffc380f976311f21eb");
        assertThat(ApiKeyStore.hash("demo-admin-key"))
                .isEqualTo("ac5bb3526d3be432ba19fb1fc0712d350c160bd2169cd24401c9fcaeaac2d860");
    }

    @Test
    void findsTheCallerForAValidKey() {
        ApiKeyStore store = ApiKeyStore.parse(config());

        Optional<Caller> user = store.authenticate(USER_KEY);
        Optional<Caller> admin = store.authenticate(ADMIN_KEY);

        assertThat(user).contains(new Caller("acme", Role.USER));
        assertThat(admin).contains(new Caller("ops", Role.ADMIN));
        assertThat(admin.get().isAdmin()).isTrue();
        assertThat(user.get().isAdmin()).isFalse();
    }

    @Test
    void rejectsUnknownBlankAndMissingKeys() {
        ApiKeyStore store = ApiKeyStore.parse(config());

        assertThat(store.authenticate("not-a-key")).isEmpty();
        assertThat(store.authenticate(USER_KEY + "x")).isEmpty();
        assertThat(store.authenticate("")).isEmpty();
        assertThat(store.authenticate("   ")).isEmpty();
        assertThat(store.authenticate(null)).isEmpty();
    }

    @Test
    void theHashItselfIsNotAValidKey() {
        // stealing the config file must not give a working key
        ApiKeyStore store = ApiKeyStore.parse(config());

        assertThat(store.authenticate(ApiKeyStore.hash(USER_KEY))).isEmpty();
    }

    @Test
    void blankConfigGivesAnEmptyStore() {
        assertThat(ApiKeyStore.parse(null).isEmpty()).isTrue();
        assertThat(ApiKeyStore.parse("").isEmpty()).isTrue();
        assertThat(ApiKeyStore.parse("  ,  ").isEmpty()).isTrue();
    }

    @Test
    void aTenantCanHaveSeveralKeysForRotation() {
        String config = "acme:user:" + ApiKeyStore.hash("old-key") + ",acme:user:" + ApiKeyStore.hash("new-key");
        ApiKeyStore store = ApiKeyStore.parse(config);

        assertThat(store.size()).isEqualTo(2);
        assertThat(store.tenants()).containsExactly("acme");
        assertThat(store.authenticate("old-key")).contains(new Caller("acme", Role.USER));
        assertThat(store.authenticate("new-key")).contains(new Caller("acme", Role.USER));
    }

    @Test
    void rejectsMalformedEntries() {
        String hash = ApiKeyStore.hash("k");

        assertThatThrownBy(() -> ApiKeyStore.parse("acme:user"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("entry 1");
        assertThatThrownBy(() -> ApiKeyStore.parse("acme:user:" + hash + ":extra"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ApiKeyStore.parse("acme:root:" + hash))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("role");
        assertThatThrownBy(() -> ApiKeyStore.parse("bad tenant:user:" + hash))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tenant");
        assertThatThrownBy(() -> ApiKeyStore.parse(":user:" + hash))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tenant");
        assertThatThrownBy(() -> ApiKeyStore.parse("acme:user:" + hash.substring(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
        assertThatThrownBy(() -> ApiKeyStore.parse("ok:user:" + hash + ",acme:user:zzzz"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("entry 2");
    }

    @Test
    void rejectsTheSameKeyTwice() {
        String hash = ApiKeyStore.hash("k");

        assertThatThrownBy(() -> ApiKeyStore.parse("a:user:" + hash + ",b:admin:" + hash.toUpperCase()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("more than once");
    }

    @Test
    void anErrorNeverContainsWhatWasPasted() {
        // someone pastes the raw key where the hash belongs: it must not end up in a log
        String rawKey = "mm_super-secret-raw-key-value";

        Throwable error = catchThrowable(() -> ApiKeyStore.parse("acme:user:" + rawKey));

        assertThat(error).isInstanceOf(IllegalArgumentException.class);
        assertThat(error.getMessage()).doesNotContain(rawKey);
    }
}
