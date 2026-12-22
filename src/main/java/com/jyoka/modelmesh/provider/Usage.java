package com.jyoka.modelmesh.provider;

/**
 * Tokens used by one answer, in the same shape for every provider.
 *
 * @param estimated true when the provider did not report token counts and the gateway
 *                  worked them out itself (about 4 characters per token). Real providers
 *                  (Claude) report exact counts and set this to false.
 */
public record Usage(long inputTokens, long outputTokens, boolean estimated) {

    /** Nothing used: a cache hit makes no provider call. */
    public static final Usage NONE = new Usage(0, 0, false);

    /** A rough token count: one token per 4 characters, at least 1 for any text. */
    public static long estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return Math.max(1, (text.length() + 3) / 4);
    }

    public long totalTokens() {
        return inputTokens + outputTokens;
    }
}
