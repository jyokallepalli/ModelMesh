package com.jyoka.modelmesh.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.gateway.GatewayResult;
import org.junit.jupiter.api.Test;

class TenantCacheKeyTest {

    @Test
    void noTenantGivesTheUnchangedPromptKey() {
        assertThat(ResponseCache.keyFor(null, "hello")).isEqualTo(ResponseCache.keyFor("hello"));
    }

    @Test
    void sameTenantAndPromptGiveTheSameKeyIgnoringOuterWhitespace() {
        assertThat(ResponseCache.keyFor("acme", "hello")).isEqualTo(ResponseCache.keyFor("acme", "  hello\n"));
    }

    @Test
    void differentTenantsGetDifferentKeysForTheSamePrompt() {
        assertThat(ResponseCache.keyFor("acme", "hello")).isNotEqualTo(ResponseCache.keyFor("globex", "hello"));
    }

    @Test
    void aTenantKeyNeverEqualsAPlainPromptKey() {
        assertThat(ResponseCache.keyFor("acme", "hello")).isNotEqualTo(ResponseCache.keyFor("hello"));
        // not even for a prompt that imitates how a tenant key could be built
        assertThat(ResponseCache.keyFor("acme", "hello"))
                .isNotEqualTo(ResponseCache.keyFor("acme\0hello"))
                .isNotEqualTo(ResponseCache.keyFor("tenant:acme\0hello"));
    }

    @Test
    void movingTextBetweenTenantAndPromptChangesTheKey() {
        assertThat(ResponseCache.keyFor("ab", "c")).isNotEqualTo(ResponseCache.keyFor("a", "bc"));
    }

    @Test
    void aTenantKeyWorksAsACacheKey() {
        ResponseCache cache = new ResponseCache(10, 60_000);
        GatewayResult answer = new GatewayResult("text", "mock-a", 1, 0);

        cache.put(ResponseCache.keyFor("acme", "hello"), answer);

        assertThat(cache.get(ResponseCache.keyFor("acme", "hello"))).contains(answer);
        assertThat(cache.get(ResponseCache.keyFor("globex", "hello"))).isEmpty();
    }
}
