package com.miqroera.miqrokey.gateway.proxy;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class CacheHitTimestampTest {

    @Test
    void cacheHitOccurredAtIsTruncatedToSecondToMatchDedupIndex() {
        Instant now = Instant.parse("2026-11-20T12:34:56.789123456Z");
        Instant truncated = CacheHitTimestamp.truncatedToSecond(now);

        assertThat(truncated).isEqualTo(Instant.parse("2026-11-20T12:34:56Z"));
        assertThat(truncated.getNano()).isZero();
    }
}
