package com.jyoka.modelmesh.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class FingerprintTest {

    @Test
    void sameParts_sameFingerprint_andItIsAHexSha256() {
        assertThat(Fingerprint.of("a", "b")).isEqualTo(Fingerprint.of("a", "b")).matches("[0-9a-f]{64}");
    }

    @Test
    void differentPartsGiveDifferentFingerprints() {
        assertThat(Fingerprint.of("a", "b")).isNotEqualTo(Fingerprint.of("a", "c"));
        assertThat(Fingerprint.of("a", "b")).isNotEqualTo(Fingerprint.of("b", "a"));
    }

    @Test
    void thePartBoundariesMatter() {
        assertThat(Fingerprint.of("ab", "c")).isNotEqualTo(Fingerprint.of("a", "bc"));
        assertThat(Fingerprint.of("a", "")).isNotEqualTo(Fingerprint.of("a"));
    }

    @Test
    void nullCountsAsEmpty() {
        assertThat(Fingerprint.of("a", null)).isEqualTo(Fingerprint.of("a", ""));
    }

    @Test
    void textWithNewlinesAndNonAsciiIsFine() {
        assertThat(Fingerprint.of("line1\nline2", "caf\u00e9 \u4e2d\u6587")).matches("[0-9a-f]{64}");
    }
}
