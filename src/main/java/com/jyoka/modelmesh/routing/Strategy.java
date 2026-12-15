package com.jyoka.modelmesh.routing;

import java.util.Locale;

public enum Strategy {
    ROUND_ROBIN,
    LOWEST_COST,
    LOWEST_LATENCY;

    /** Accepts "round-robin", "ROUND_ROBIN", etc.; returns the fallback for anything else. */
    public static Strategy parse(String value, Strategy fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
