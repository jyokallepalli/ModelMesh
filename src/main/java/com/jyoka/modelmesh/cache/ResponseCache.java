package com.jyoka.modelmesh.cache;

import com.jyoka.modelmesh.gateway.GatewayResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * In-memory response cache: least-recently-used eviction once maxEntries is
 * reached, and entries expire ttlMs after they were stored. The key is a
 * SHA-256 hash of the prompt, so large prompts do not sit in memory as keys.
 */
public class ResponseCache {

    private record CacheEntry(GatewayResult result, long expiresAtNanos) {}

    private final Map<String, CacheEntry> entries;
    private final long ttlNanos;
    private final LongSupplier nanoClock;

    public ResponseCache(int maxEntries, long ttlMs) {
        this(maxEntries, ttlMs, System::nanoTime);
    }

    public ResponseCache(int maxEntries, long ttlMs, LongSupplier nanoClock) {
        this.ttlNanos = ttlMs * 1_000_000L;
        this.nanoClock = nanoClock;
        // access-ordered: get() moves an entry to the "most recent" end
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                return size() > maxEntries;
            }
        };
    }

    public synchronized Optional<GatewayResult> get(String key) {
        CacheEntry entry = entries.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (nanoClock.getAsLong() - entry.expiresAtNanos() >= 0) {
            entries.remove(key);
            return Optional.empty();
        }
        return Optional.of(entry.result());
    }

    public synchronized void put(String key, GatewayResult result) {
        entries.put(key, new CacheEntry(result, nanoClock.getAsLong() + ttlNanos));
    }

    public synchronized int size() {
        return entries.size();
    }

    public static String keyFor(String prompt) {
        return sha256Hex(prompt.strip());
    }

    /**
     * The key for a prompt asked by a tenant: the hash of the tenant, a dot, then the hash
     * of the prompt. Two tenants never share an entry, so one tenant can never be served
     * another tenant's answer. With no tenant (authentication off) it is the plain prompt key.
     * The two parts are hashed separately, so no tenant and prompt can be chosen to build the
     * same key as a different pair, and a tenant key can never equal a plain prompt key.
     */
    public static String keyFor(String tenant, String prompt) {
        if (tenant == null) {
            return keyFor(prompt);
        }
        return sha256Hex(tenant) + "." + sha256Hex(prompt.strip());
    }

    /**
     * The key for a request that also requires capabilities. With none it is exactly the key above;
     * with some, a third part is added (the sorted requirements, hashed), so an answer written by a
     * provider without a required capability can never be served to a request that needs it.
     */
    public static String keyFor(String tenant, String prompt, java.util.Set<String> requires) {
        String base = keyFor(tenant, prompt);
        if (requires == null || requires.isEmpty()) {
            return base;
        }
        return base + "." + sha256Hex(String.join(",", new java.util.TreeSet<>(requires)));
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
