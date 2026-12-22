package com.jyoka.modelmesh.budget;

/**
 * Money spent by a tenant in one budget window, in millionths of a US dollar (whole numbers add up exactly,
 * floating point dollars would not). A window is a number: the epoch second divided by the window length.
 */
public interface BudgetStore {

    /** What the tenant has spent in this window so far (0 when nothing). */
    long spentMicros(String tenant, long window);

    /** Adds to the tenant's spend in this window and returns the new total. The entry is forgotten after ttlMs. */
    long addMicros(String tenant, long window, long micros, long ttlMs);
}
