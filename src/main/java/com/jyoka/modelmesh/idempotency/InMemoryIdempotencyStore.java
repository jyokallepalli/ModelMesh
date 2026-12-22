package com.jyoka.modelmesh.idempotency;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** One-instance store. Bounded: when full, expired entries go first, then the oldest. */
public class InMemoryIdempotencyStore implements IdempotencyStore {

    private static final class Entry {
        final String fingerprint;
        String body;          // null while the request is running
        long expiresAtMs;

        Entry(String fingerprint, long expiresAtMs) {
            this.fingerprint = fingerprint;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final LongSupplier clockMs;
    private final int maxEntries;
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    public InMemoryIdempotencyStore(int maxEntries) {
        this(maxEntries, System::currentTimeMillis);
    }

    public InMemoryIdempotencyStore(int maxEntries, LongSupplier clockMs) {
        this.maxEntries = Math.max(1, maxEntries);
        this.clockMs = clockMs;
    }

    @Override
    public synchronized Claim claim(String scopedKey, String fingerprint, long inProgressMs) {
        long now = clockMs.getAsLong();
        Entry existing = entries.get(scopedKey);
        if (existing != null && existing.expiresAtMs <= now) {
            entries.remove(scopedKey);
            existing = null;
        }
        if (existing == null) {
            makeRoom(now);
            entries.put(scopedKey, new Entry(fingerprint, now + Math.max(1, inProgressMs)));
            return Claim.NEW;
        }
        if (!existing.fingerprint.equals(fingerprint)) {
            return Claim.MISMATCH;
        }
        return existing.body == null ? Claim.IN_PROGRESS : Claim.replay(existing.body);
    }

    @Override
    public synchronized void complete(String scopedKey, String fingerprint, String body, long ttlMs) {
        Entry entry = new Entry(fingerprint, clockMs.getAsLong() + Math.max(1, ttlMs));
        entry.body = body;
        entries.remove(scopedKey); // re-insert at the end: it is now the newest
        entries.put(scopedKey, entry);
    }

    @Override
    public synchronized void release(String scopedKey) {
        entries.remove(scopedKey);
    }

    public synchronized int size() {
        return entries.size();
    }

    private void makeRoom(long now) {
        if (entries.size() < maxEntries) {
            return;
        }
        entries.values().removeIf(e -> e.expiresAtMs <= now);
        Iterator<Map.Entry<String, Entry>> oldest = entries.entrySet().iterator();
        while (entries.size() >= maxEntries && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }
}
