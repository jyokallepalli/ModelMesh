package com.jyoka.modelmesh.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.gateway.GatewayResult;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ResponseCacheTest {

    private final AtomicLong nowNanos = new AtomicLong();

    private static GatewayResult result(String text) {
        return new GatewayResult(text, "mock-a", 1, 0);
    }

    private void advanceMs(long ms) {
        nowNanos.addAndGet(ms * 1_000_000L);
    }

    @Test
    void returnsWhatWasStored() {
        ResponseCache cache = new ResponseCache(10, 1000, nowNanos::get);

        cache.put("k", result("answer"));

        assertThat(cache.get("k")).contains(result("answer"));
    }

    @Test
    void missesForAnUnknownKey() {
        ResponseCache cache = new ResponseCache(10, 1000, nowNanos::get);

        assertThat(cache.get("nope")).isEmpty();
    }

    @Test
    void entriesExpireAfterTheTtl() {
        ResponseCache cache = new ResponseCache(10, 1000, nowNanos::get);
        cache.put("k", result("answer"));

        advanceMs(999);
        assertThat(cache.get("k")).isPresent();

        advanceMs(1);
        assertThat(cache.get("k")).isEmpty();
        assertThat(cache.size()).isZero();
    }

    @Test
    void evictsTheLeastRecentlyUsedEntryWhenFull() {
        ResponseCache cache = new ResponseCache(2, 60_000, nowNanos::get);
        cache.put("a", result("A"));
        cache.put("b", result("B"));
        cache.get("a"); // a is now more recent than b

        cache.put("c", result("C"));

        assertThat(cache.get("b")).isEmpty();
        assertThat(cache.get("a")).isPresent();
        assertThat(cache.get("c")).isPresent();
    }

    @Test
    void keyIsStableAndIgnoresSurroundingWhitespace() {
        assertThat(ResponseCache.keyFor("hello")).isEqualTo(ResponseCache.keyFor("  hello\n"));
        assertThat(ResponseCache.keyFor("hello")).isNotEqualTo(ResponseCache.keyFor("Hello"));
        assertThat(ResponseCache.keyFor("hello")).hasSize(64);
    }
}
