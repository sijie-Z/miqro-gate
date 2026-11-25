package com.miqroera.miqrokey.controlplane.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The REJECT boundary is a product red line: this product blocks a request only
 * when a rule marked REJECT has actually been reached (ADR-0020). Anything that
 * blocks earlier than the configured limit is blocking traffic the operator
 * never asked to block.
 */
@DisplayName("Quota REJECT boundary")
class QuotaWatermarkBoundaryTest {

    @Test
    @DisplayName("usage strictly below the limit never reaches it")
    void belowTheLimitDoesNotBlock() {
        // These all rounded up to 100.00% before the comparison was made exact, so
        // each one blocked a request while usage was still under the limit.
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("999950"), 1_000_000)).isFalse();
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("99995"), 100_000)).isFalse();
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("199999"), 200_000)).isFalse();
        // The tightest case: one unit short of a limit of one.
        assertThat(QuotaWatermarks.reachesTheLimit(BigDecimal.ZERO, 1)).isFalse();
        // COST rules carry a fraction; 99.995 < 100 must not block.
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("99.995"), 100)).isFalse();
    }

    @Test
    @DisplayName("usage at or above the limit reaches it")
    void atOrAboveTheLimitBlocks() {
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("1000000"), 1_000_000)).isTrue();
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("1000001"), 1_000_000)).isTrue();
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("100"), 100)).isTrue();
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("100.004"), 100)).isTrue();
    }

    @Test
    @DisplayName("the displayed percentage is still rounded, only the decision is exact")
    void displayPercentageStillRounds() {
        // 999950/1000000 is 99.995%, which the console shows as 100.00 — that is a
        // display rounding, and it must not be what decides the block.
        assertThat(QuotaWatermarks.reachesTheLimit(new BigDecimal("999950"), 1_000_000)).isFalse();
    }
}
