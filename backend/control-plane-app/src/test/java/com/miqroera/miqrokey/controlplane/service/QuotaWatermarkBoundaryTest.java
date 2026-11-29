package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.domain.model.QuotaAction;
import com.miqroera.miqrokey.domain.model.QuotaMetric;
import com.miqroera.miqrokey.domain.model.QuotaPeriod;
import com.miqroera.miqrokey.domain.model.QuotaRule;
import com.miqroera.miqrokey.domain.model.QuotaRuleStatus;
import com.miqroera.miqrokey.domain.model.QuotaScopeType;
import com.miqroera.miqrokey.domain.usage.UsageStatsAggregator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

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

    @Test
    @DisplayName("TOKENS 判定只看上游用量：合并等待者的 token 不再重复计入")
    void tokenWatermarkCountsUpstreamOnly() {
        // One upstream call of 100 tokens that two waiters coalesced onto: the
        // observed view is 200 (each waiter repeats the leader's usage), the upstream
        // view is 100. A limit of 150 sits between them, so the two 口径 give
        // opposite verdicts — which is exactly why the metric must pick one.
        AdminUsageStatsService stats = org.mockito.Mockito.mock(AdminUsageStatsService.class);
        org.mockito.Mockito
                .when(stats.summaryObservedUncapped(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(summaryWithTokens(200, 100));

        QuotaWatermarks watermarks = new QuotaWatermarks(stats);
        assertThat(watermarks.evaluate(TENANT, rule(QuotaMetric.TOKENS, 150)).exceeded())
                .as("upstream 100 < 150, so the rule is not reached").isFalse();
        assertThat(watermarks.evaluate(TENANT, rule(QuotaMetric.TOKENS, 100)).exceeded())
                .as("upstream 100 >= 100 reaches the limit").isTrue();
    }

    @Test
    @DisplayName("VIRTUAL_KEY 规则把 key id 传给水位聚合，而不是用户/项目维度（ADR-0029 D6）")
    void virtualKeyScopePassesTheKeyDimension() {
        AdminUsageStatsService stats = org.mockito.Mockito.mock(AdminUsageStatsService.class);
        org.mockito.Mockito
                .when(stats.summaryObservedUncapped(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(summaryWithTokens(0, 0));
        QuotaWatermarks watermarks = new QuotaWatermarks(stats);
        java.util.UUID keyId = java.util.UUID.randomUUID();

        watermarks.evaluate(TENANT, rule(QuotaScopeType.VIRTUAL_KEY, keyId, QuotaMetric.TOKENS, 500));

        org.mockito.Mockito.verify(stats).summaryObservedUncapped(org.mockito.ArgumentMatchers.eq(TENANT),
                org.mockito.ArgumentMatchers.eq("project"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(keyId));
    }

    private static final UUID TENANT = java.util.UUID.randomUUID();
    private static final UUID SCOPE = java.util.UUID.randomUUID();

    private static QuotaRule rule(QuotaMetric metric, long limit) {
        return rule(QuotaScopeType.USER, SCOPE, metric, limit);
    }

    private static QuotaRule rule(QuotaScopeType scopeType, java.util.UUID scopeId, QuotaMetric metric, long limit) {
        java.time.Instant now = java.time.Instant.now();
        return new QuotaRule(java.util.UUID.randomUUID(), TENANT, scopeType, scopeId, metric, QuotaPeriod.DAILY,
                QuotaAction.REJECT, limit, 90, QuotaRuleStatus.ACTIVE, java.util.UUID.randomUUID(), 0L, now, now);
    }

    private static UsageStatsAggregator.UsageSummary summaryWithTokens(long observedInput, long upstreamInput) {
        UsageStatsAggregator.GroupSummary totals = new UsageStatsAggregator.GroupSummary("TOTALS", "Totals",
                new UsageStatsAggregator.Requests(1, 1, 0, 0), new UsageStatsAggregator.Tokens(observedInput, 0, 0, 0),
                new UsageStatsAggregator.Tokens(upstreamInput, 0, 0, 0),
                new UsageStatsAggregator.Cost(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        UsageStatsAggregator.CostParts.ZERO, UsageStatsAggregator.CostParts.ZERO),
                UsageStatsAggregator.PricingStatus.COMPLETE, UsageStatsAggregator.PricingGap.NONE,
                new UsageStatsAggregator.Outcomes(1, 0, 0, null, null, null, null, null, null));
        return new UsageStatsAggregator.UsageSummary("project", java.util.List.of(), totals);
    }
}
