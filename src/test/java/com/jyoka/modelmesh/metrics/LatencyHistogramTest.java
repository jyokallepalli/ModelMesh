package com.jyoka.modelmesh.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LatencyHistogramTest {

    @Test
    void percentilesOfOneToOneHundred() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int ms = 1; ms <= 100; ms++) {
            histogram.record(ms);
        }

        LatencySummary summary = histogram.summary();

        assertThat(summary.count()).isEqualTo(100);
        assertThat(summary.p50Ms()).isEqualTo(50);
        assertThat(summary.p95Ms()).isEqualTo(95);
        assertThat(summary.p99Ms()).isEqualTo(99);
        assertThat(summary.maxMs()).isEqualTo(100);
        assertThat(summary.meanMs()).isEqualTo(50.5);
    }

    @Test
    void emptyHistogramReportsZeros() {
        LatencySummary summary = new LatencyHistogram().summary();

        assertThat(summary.count()).isZero();
        assertThat(summary.p99Ms()).isZero();
        assertThat(summary.meanMs()).isZero();
    }

    @Test
    void aSingleValueIsReportedExactlyEvenInACoarseBucket() {
        LatencyHistogram histogram = new LatencyHistogram();

        histogram.record(1005); // the 1010 ms bucket, but the value itself is 1005

        assertThat(histogram.percentile(0.5)).isEqualTo(1005);
    }

    @Test
    void valuesAboveOneSecondUseTenMillisecondBuckets() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (int i = 0; i < 99; i++) {
            histogram.record(2000);
        }
        histogram.record(5000);

        assertThat(histogram.percentile(0.99)).isEqualTo(2000);
        assertThat(histogram.percentile(1.0)).isEqualTo(5000);
    }

    @Test
    void valuesAboveTenSecondsLandInTheOverflowBucket() {
        LatencyHistogram histogram = new LatencyHistogram();

        histogram.record(20_000);

        assertThat(histogram.percentile(0.5)).isEqualTo(20_000);
        assertThat(histogram.maxMs()).isEqualTo(20_000);
    }

    @Test
    void countAtMostCountsCumulatively() {
        LatencyHistogram histogram = new LatencyHistogram();
        for (long ms : new long[] {5, 5, 10, 100, 3000}) {
            histogram.record(ms);
        }

        assertThat(histogram.countAtMost(5)).isEqualTo(2);
        assertThat(histogram.countAtMost(10)).isEqualTo(3);
        assertThat(histogram.countAtMost(100)).isEqualTo(4);
        assertThat(histogram.countAtMost(2500)).isEqualTo(4);
        assertThat(histogram.countAtMost(5000)).isEqualTo(5);
    }

    @Test
    void negativeValuesCountAsZero() {
        LatencyHistogram histogram = new LatencyHistogram();

        histogram.record(-5);

        assertThat(histogram.count()).isEqualTo(1);
        assertThat(histogram.countAtMost(0)).isEqualTo(1);
    }

    @Test
    void resetClearsEverything() {
        LatencyHistogram histogram = new LatencyHistogram();
        histogram.record(40);

        histogram.reset();

        assertThat(histogram.count()).isZero();
        assertThat(histogram.maxMs()).isZero();
        assertThat(histogram.percentile(0.99)).isZero();
    }
}
