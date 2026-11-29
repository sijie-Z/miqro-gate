package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.domain.model.QuotaMetric;
import com.miqroera.miqrokey.domain.model.QuotaRule;
import com.miqroera.miqrokey.domain.usage.UsageStatsAggregator.PricingGap;
import com.miqroera.miqrokey.domain.usage.UsageStatsAggregator.PricingStatus;
import com.miqroera.miqrokey.domain.usage.UsageStatsAggregator.UsageSummary;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

/**
 * Live watermark of a quota rule for its current UTC window (#684). The
 * admin/self-service views and the soft-landing enforcement evaluator must
 * derive the same level from the same numbers, so both go through this
 * component instead of each aggregating usage on their own. COST watermarks the
 * priced upstream cost of the window in CNY (#683).
 *
 * <p>
 * "Priced" is a real qualifier, so the reading carries its own provenance
 * (#943): a COST watermark whose window holds usage that no price snapshot
 * covers is a <b>lower bound</b>, and it now says so instead of reading as a
 * definite zero. {@code level} is deliberately unchanged by that gap — what an
 * unpriceable window should do to a REJECT rule is a product decision (#943
 * question 2), not something a display fix settles.
 */
@Component
class QuotaWatermarks {

    /** Fixed guidance tier (#683): Tencent's "即将超限" state sits at 90%. */
    static final int NEAR_LIMIT_PERCENT = 90;
    static final String EXCEEDED = "EXCEEDED";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final AdminUsageStatsService usageStatsService;

    QuotaWatermarks(AdminUsageStatsService usageStatsService) {
        this.usageStatsService = usageStatsService;
    }

    Watermark evaluate(UUID tenantId, QuotaRule rule) {
        AdminQuotaRuleService.Window window = AdminQuotaRuleService.window(rule.period());
        // Exhaustive dispatch (ADR-0029 D6): a switch EXPRESSION makes a future
        // QuotaScopeType constant a compile error here. The old pair of ternary
        // expressions silently mapped every non-USER scope id to null, which would
        // make a VIRTUAL_KEY rule watermark the whole tenant with no compile error.
        ScopeFilter filter = switch (rule.scopeType()) {
            case USER -> new ScopeFilter(rule.scopeId(), null, null);
            case PROJECT -> new ScopeFilter(null, rule.scopeId(), null);
            case VIRTUAL_KEY -> new ScopeFilter(null, null, rule.scopeId());
        };
        // Uncapped variant (#683): a YEARLY window spans 365 days, beyond the
        // 93-day guard on the public usage API. Observed reading (#1002): a
        // watermark is a verdict on what the gateway measured, so a usage
        // adjustment booked afterwards must not raise or lower it — the ledger
        // (#709) belongs to the reporting/billing numbers, not to this one.
        UsageSummary summary = usageStatsService.summaryObservedUncapped(tenantId, "project", window.from(),
                window.to(), filter.userId(), filter.projectId(), filter.virtualKeyId());
        BigDecimal used = switch (rule.metric()) {
            // Upstream-only, like REQUESTS (requests.upstream()) and COST
            // (cost.upstreamPaid()): a coalesced waiter carries the leader's tokens but
            // never spent them upstream. Counting them would charge one call N times
            // against a TOKENS limit while charging it once against COST. The two views
            // are identical unless single-flight coalescing is enabled (ADR-0008,
            // disabled by default).
            case TOKENS -> BigDecimal.valueOf(summary.totals().upstreamTokens().total());
            case REQUESTS -> BigDecimal.valueOf(summary.totals().requests().upstream());
            case COST -> summary.totals().cost().upstreamPaid();
        };
        BigDecimal usedPct = percentage(used, rule.limitValue());
        // Severity order: full > fixed 90% guidance tier > the rule's own warn.
        String level = reachesTheLimit(used, rule.limitValue())
                ? EXCEEDED
                : usedPct.compareTo(BigDecimal.valueOf(NEAR_LIMIT_PERCENT)) >= 0
                        ? "NEAR_LIMIT"
                        : usedPct.compareTo(BigDecimal.valueOf(rule.warnPercent())) >= 0 ? "WARNING" : "NORMAL";
        // #943: only a COST rule claims anything about money, so only it carries the
        // pricing status — a TOKENS rule counts its tokens in full however the same
        // window happens to be priced, and a caveat there would be noise.
        boolean cost = rule.metric() == QuotaMetric.COST;
        return new Watermark(used, usedPct, level, cost ? summary.totals().pricingStatus() : null,
                cost ? summary.totals().unpriced() : null, window.from(), window.to());
    }

    /**
     * The enforcement boundary on the raw reading: the reading {@code used} reached
     * {@code limitValue} (#684).
     *
     * <p>
     * Compared on the raw values, not on the rounded percentage. Rounding to two
     * decimals before the comparison put the boundary 0.005% <em>below</em> the
     * limit: {@code 999950 / 1000000} rounded to {@code 100.00} and blocked a
     * request while usage was still strictly under it, which is a red-line
     * violation for this product — it blocks traffic the operator never asked to
     * block (ADR-0020). The displayed percentage is still rounded; only the
     * decision is exact.
     * </p>
     */
    static boolean reachesTheLimit(BigDecimal used, long limitValue) {
        return used.compareTo(BigDecimal.valueOf(limitValue)) >= 0;
    }

    private static BigDecimal percentage(BigDecimal used, long limitValue) {
        return used.multiply(HUNDRED).divide(BigDecimal.valueOf(limitValue), 2, RoundingMode.HALF_UP);
    }

    /** Exactly one of the three scope dimensions is non-null. */
    private record ScopeFilter(UUID userId, UUID projectId, UUID virtualKeyId) {
    }

    record Watermark(BigDecimal used, BigDecimal usedPct, String level, PricingStatus pricingStatus,
            PricingGap unpriced, Instant from, Instant to) {

        /** The enforcement verdict: usage reached 100% of the limit (#684). */
        boolean exceeded() {
            return EXCEEDED.equals(level);
        }
    }
}
