package com.jyoka.modelmesh.api;

public record ChatResponse(String text, String provider, long latencyMs, int attempts, int failovers) {}
