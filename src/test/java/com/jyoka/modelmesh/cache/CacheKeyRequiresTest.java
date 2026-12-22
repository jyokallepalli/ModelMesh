package com.jyoka.modelmesh.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class CacheKeyRequiresTest {

    @Test
    void noRequirementsGivesExactlyTheOldKey() {
        assertThat(ResponseCache.keyFor("acme", "hello", Set.of())).isEqualTo(ResponseCache.keyFor("acme", "hello"));
        assertThat(ResponseCache.keyFor(null, "hello", null)).isEqualTo(ResponseCache.keyFor("hello"));
    }

    @Test
    void requirementsChangeTheKeyButNotTheirOrder() {
        String plain = ResponseCache.keyFor("acme", "hello", Set.of());
        String reasoning = ResponseCache.keyFor("acme", "hello", Set.of("reasoning"));
        String both = ResponseCache.keyFor("acme", "hello", Set.of("reasoning", "long-context"));
        String bothAgain = ResponseCache.keyFor("acme", "hello", new java.util.LinkedHashSet<>(java.util.List.of("long-context", "reasoning")));

        assertThat(reasoning).isNotEqualTo(plain);
        assertThat(both).isNotEqualTo(reasoning);
        assertThat(both).isEqualTo(bothAgain);
    }

    @Test
    void requirementsNeverMakeTwoTenantsShareAKey() {
        assertThat(ResponseCache.keyFor("a", "p", Set.of("x"))).isNotEqualTo(ResponseCache.keyFor("b", "p", Set.of("x")));
        assertThat(ResponseCache.keyFor(null, "p", Set.of("x"))).isNotEqualTo(ResponseCache.keyFor("a", "p", Set.of("x")));
    }
}
