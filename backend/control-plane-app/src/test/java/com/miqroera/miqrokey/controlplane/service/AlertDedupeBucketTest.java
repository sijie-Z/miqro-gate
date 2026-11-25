package com.miqroera.miqrokey.controlplane.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rule's {@code dedupeMinutes} is what decides the alarm cadence.
 *
 * <p>
 * It is persisted, validated and documented in the API contract and the schema,
 * but the evaluator used to bucket every non-scoped metric by a hard-coded hour
 * — so an operator who set 5 minutes or 1440 silently got 60, and could not
 * tell from the UI that their setting did nothing.
 * </p>
 */
@DisplayName("AlertEvaluator.dedupeBucket")
class AlertDedupeBucketTest {

    private static final Instant T = Instant.parse("2026-03-04T05:06:07Z");

    @Test
    @DisplayName("a one-hour rule buckets to the top of the hour")
    void sixtyMinutesBucketsToTheHour() {
        assertThat(AlertEvaluator.dedupeBucket(T, 60))
                .isEqualTo(Instant.parse("2026-03-04T05:00:00Z").getEpochSecond());
        // Anywhere inside the hour is the same bucket.
        assertThat(AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T05:59:59Z"), 60))
                .isEqualTo(AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T05:00:00Z"), 60));
        // The next hour is a different one.
        assertThat(AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T06:00:00Z"), 60))
                .isNotEqualTo(AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T05:59:59Z"), 60));
    }

    @Test
    @DisplayName("a five-minute rule gets five-minute buckets, not an hour")
    void fiveMinutesBucketsEveryFiveMinutes() {
        long a = AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T05:00:00Z"), 5);
        long b = AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T05:04:59Z"), 5);
        long c = AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T05:05:00Z"), 5);

        assertThat(a).isEqualTo(b);
        assertThat(c).isEqualTo(a + 300);
        // The old behaviour would have collapsed all three into one bucket.
        assertThat(a).isNotEqualTo(c);
    }

    @Test
    @DisplayName("a daily rule buckets to the UTC day boundary")
    void oneDayBucketsToMidnightUtc() {
        assertThat(AlertEvaluator.dedupeBucket(Instant.parse("2026-03-04T23:59:59Z"), 1440))
                .isEqualTo(Instant.parse("2026-03-04T00:00:00Z").getEpochSecond());
        assertThat(AlertEvaluator.dedupeBucket(Instant.parse("2026-03-05T00:00:00Z"), 1440))
                .isEqualTo(Instant.parse("2026-03-05T00:00:00Z").getEpochSecond());
    }

    @Test
    @DisplayName("a degenerate interval is clamped to one minute instead of dividing by zero")
    void nonPositiveIntervalIsClamped() {
        assertThat(AlertEvaluator.dedupeBucket(T, 0)).isEqualTo(AlertEvaluator.dedupeBucket(T, 1));
        assertThat(AlertEvaluator.dedupeBucket(T, -10)).isEqualTo(AlertEvaluator.dedupeBucket(T, 1));
    }
}
