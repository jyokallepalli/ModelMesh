package com.jyoka.modelmesh.api;

/**
 * @param cache hit (served from cache), miss (fresh answer, now cached),
 *              coalesced (shared the answer of an identical in-flight request),
 *              or bypass (Cache-Control: no-cache)
 */
public record ChatResponse(String text, String provider, long latencyMs, int attempts,
                           int failovers, String cache) {}
