package com.jyoka.modelmesh.budget;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Spend kept in this process only: right for one instance, and for tests. */
public class InMemoryBudgetStore implements BudgetStore {

    private final ConcurrentHashMap<String, AtomicLong> spent = new ConcurrentHashMap<>();
    private volatile long newestWindow = Long.MIN_VALUE;

    private static String key(String tenant, long window) {
        return window + "|" + tenant;
    }

    @Override
    public long spentMicros(String tenant, long window) {
        AtomicLong value = spent.get(key(tenant, window));
        return value == null ? 0 : value.get();
    }

    @Override
    public long addMicros(String tenant, long window, long micros, long ttlMs) {
        if (window > newestWindow) {
            newestWindow = window;
            // a new window has started: the old ones can never be read again
            spent.keySet().removeIf(k -> Long.parseLong(k.substring(0, k.indexOf('|'))) < window - 1);
        }
        return spent.computeIfAbsent(key(tenant, window), k -> new AtomicLong()).addAndGet(micros);
    }
}
