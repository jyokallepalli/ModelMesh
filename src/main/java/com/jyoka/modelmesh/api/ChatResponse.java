package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.provider.Usage;

/**
 * @param cache hit (served from cache), miss (fresh answer, now cached),
 *              coalesced (shared the answer of an identical in-flight request),
 *              or bypass (Cache-Control: no-cache)
 * @param model the model that wrote the answer
 * @param usage tokens this request used: zero for hit and coalesced, which made no provider call
 *              of their own; "estimated" is true when the provider does not report token counts
 * @param finishReason stop (finished), length (cut off at the token limit) or other
 * @param costUsd what the usage cost at the answering provider's configured prices (0 if none are set)
 */
public record ChatResponse(String text, String provider, long latencyMs, int attempts,
                           int failovers, String cache, String model, Usage usage, String finishReason,
                           double costUsd) {
    public ChatResponse(String text, String provider, long latencyMs, int attempts, int failovers, String cache,
                        String model, Usage usage, String finishReason) {
        this(text, provider, latencyMs, attempts, failovers, cache, model, usage, finishReason, 0.0);
    }

    public ChatResponse(String text, String provider, long latencyMs, int attempts, int failovers, String cache) {
        this(text, provider, latencyMs, attempts, failovers, cache, provider, Usage.NONE, "stop", 0.0);
    }
}
