package com.jyoka.modelmesh.tracing;

/**
 * The part of a trace that travels between services: W3C Trace Context, the {@code traceparent} header
 * ({@code 00-<32 hex trace id>-<16 hex span id>-<2 hex flags>}).
 *
 * @param spanId the span that is the parent of whatever happens next
 * @param sampled whether the sender is recording this trace (flag bit 0)
 */
public record TraceContext(String traceId, String spanId, boolean sampled) {

    public static final String HEADER = "traceparent";

    /** The parsed header, or null if it is missing or not valid (a bad header is ignored, never an error). */
    public static TraceContext parse(String header) {
        if (header == null) {
            return null;
        }
        String[] parts = header.trim().toLowerCase(java.util.Locale.ROOT).split("-", -1);
        if (parts.length < 4 || !isHex(parts[0], 2) || parts[0].equals("ff")
                || !isHex(parts[1], 32) || !isHex(parts[2], 16) || !isHex(parts[3], 2)) {
            return null;
        }
        if (parts[0].equals("00") && parts.length != 4) {
            return null; // version 00 has exactly four fields
        }
        if (allZero(parts[1]) || allZero(parts[2])) {
            return null;
        }
        boolean sampled = (Integer.parseInt(parts[3], 16) & 1) == 1;
        return new TraceContext(parts[1], parts[2], sampled);
    }

    public String header() {
        return "00-" + traceId + "-" + spanId + "-" + (sampled ? "01" : "00");
    }

    private static boolean isHex(String s, int length) {
        if (s.length() != length) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                return false;
            }
        }
        return true;
    }

    private static boolean allZero(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != '0') {
                return false;
            }
        }
        return true;
    }
}
