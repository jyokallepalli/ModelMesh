package com.jyoka.modelmesh.metrics;

/** Latency figures in milliseconds. Percentiles come from histogram buckets (see LatencyHistogram). */
public record LatencySummary(long count, double meanMs, long p50Ms, long p95Ms, long p99Ms, long maxMs) {}
