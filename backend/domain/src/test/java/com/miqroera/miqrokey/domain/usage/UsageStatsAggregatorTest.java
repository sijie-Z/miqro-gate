package com.miqroera.miqrokey.domain.usage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract tests for the pure cost/outcome aggregation: lifecycle outcomes
 * (#758) and the per-row cost estimate behind the records list.
 *
 * <p>
 * Rows now carry the cost their own frozen prices produce (#710), so the
 * aggregate takes no price table — the {@code *Cost} arguments below are the
 * undivided {@code tokens × unit_price} sums the SQL layer would produce.
 * </p>
 */
@DisplayName("UsageStatsAggregator")
class UsageStatsAggregatorTest {

    private static final UUID PRODUCT = UUID.randomUUID();
    private static final String MODEL = "claude-3-7-sonnet";

    /**
     * Input priced at 1.00/M, output at 2.00/M: 1000/1e6×1 + 500/1e6×2 → 2000
     * undivided.
     */
    private static final BigDecimal INPUT_COST = new BigDecimal("1000");
    private static final BigDecimal OUTPUT_COST = new BigDecimal("1000");

    private static UsageStatsAggregator.UsageAggRow row(CacheLevel level, long requests,
            UsageStatsAggregator.UsageAggRow.Outcome outcome) {
        return new UsageStatsAggregator.UsageAggRow("g", "G", PRODUCT, MODEL, level, requests,
                new TokenBucket(1_000L, 500L, null, null, null, null, 1_500L, null), INPUT_COST, OUTPUT_COST,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                UsageStatsAggregator.PricingGap.NONE, outcome);
    }

    @Nested
    @DisplayName("upstream-only token view")
    class UpstreamTokens {

        @Test
        @DisplayName("a coalesced waiter carries the leader's tokens but is not upstream spend")
        void coalescedWaitersDoNotCount() {
            // Same shape the real gateway writes (ProxyController.publishCoalescedUsage):
            // a COALESCED row repeats the leader's usage. It never reached the provider,
            // so the quota must not charge it a second time.
            UsageStatsAggregator.UsageSummary summary = UsageStatsAggregator.aggregate("project",
                    List.of(row(CacheLevel.UPSTREAM, 1, null), row(CacheLevel.COALESCED, 2, null)), List.of());

            assertThat(summary.totals().tokens().total()).as("observed: both rows").isEqualTo(3_000);
            assertThat(summary.totals().upstreamTokens().total()).as("upstream: the one UPSTREAM row").isEqualTo(1_500);
        }

        @Test
        @DisplayName("without coalescing both views are identical")
        void identicalWithoutCoalescing() {
            UsageStatsAggregator.UsageSummary summary = UsageStatsAggregator.aggregate("project",
                    List.of(row(CacheLevel.UPSTREAM, 1, null), row(CacheLevel.UPSTREAM, 1, null)), List.of());

            assertThat(summary.totals().upstreamTokens()).isEqualTo(summary.totals().tokens());
        }
    }

    @Nested
    @DisplayName("Lifecycle outcomes (#758)")
    class Outcomes {

        @Test
        @DisplayName("derives succeeded from forwarded minus failed minus cancelled")
        void derivesSucceededCounts() {
            UsageStatsAggregator.UsageAggRow.Outcome outcome = new UsageStatsAggregator.UsageAggRow.Outcome(1, 1,
                    10_000, 4, 3_000, 2);
            UsageStatsAggregator.UsageSummary summary = UsageStatsAggregator.aggregate("model",
                    List.of(row(CacheLevel.UPSTREAM, 4, outcome)), List.of());

            UsageStatsAggregator.Outcomes o = summary.totals().outcomes();
            assertThat(o.succeeded()).isEqualTo(2);
            assertThat(o.failed()).isEqualTo(1);
            assertThat(o.cancelled()).isEqualTo(1);
            assertThat(o.avgDurationMs()).isEqualTo(2_500);
            assertThat(o.avgTtfbMs()).isEqualTo(1_500);
        }

        @Test
        @DisplayName("averages are null when nothing observed them, and rows without a lifecycle count as success")
        void nullAveragesWhenUnobserved() {
            UsageStatsAggregator.UsageSummary summary = UsageStatsAggregator
                    .aggregate("model",
                            List.of(row(CacheLevel.UPSTREAM, 2, UsageStatsAggregator.UsageAggRow.Outcome.NONE),
                                    row(CacheLevel.COALESCED, 1, UsageStatsAggregator.UsageAggRow.Outcome.NONE)),
                            List.of());

            UsageStatsAggregator.Outcomes o = summary.totals().outcomes();
            assertThat(o.succeeded()).isEqualTo(3);
            assertThat(o.failed()).isZero();
            assertThat(o.cancelled()).isZero();
            assertThat(o.avgDurationMs()).isNull();
            assertThat(o.avgTtfbMs()).isNull();
        }

        @Test
        @DisplayName("merges outcomes into the totals alongside the token buckets")
        void mergesIntoTotals() {
            UsageStatsAggregator.UsageAggRow.Outcome a = new UsageStatsAggregator.UsageAggRow.Outcome(0, 0, 2_000, 2,
                    1_000, 1);
            UsageStatsAggregator.UsageAggRow.Outcome b = new UsageStatsAggregator.UsageAggRow.Outcome(1, 0, 4_000, 2,
                    5_000, 1);
            UsageStatsAggregator.UsageSummary summary = UsageStatsAggregator.aggregate("model",
                    List.of(new UsageStatsAggregator.UsageAggRow("a", "A", PRODUCT, MODEL, CacheLevel.UPSTREAM, 2, null,
                            INPUT_COST, OUTPUT_COST, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                            UsageStatsAggregator.PricingGap.NONE, a),
                            new UsageStatsAggregator.UsageAggRow("b", "B", PRODUCT, MODEL, CacheLevel.UPSTREAM, 1, null,
                                    INPUT_COST, OUTPUT_COST, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                                    BigDecimal.ZERO, UsageStatsAggregator.PricingGap.NONE, b)),
                    List.of());

            UsageStatsAggregator.Outcomes totals = summary.totals().outcomes();
            assertThat(totals.succeeded()).isEqualTo(2);
            assertThat(totals.failed()).isEqualTo(1);
            assertThat(totals.avgDurationMs()).isEqualTo(1_500);
            assertThat(totals.avgTtfbMs()).isEqualTo(3_000);
        }
    }

    @Nested
    @DisplayName("Per-row price estimate (#758) — one rule, token-aware (#710)")
    class PricedCost {

        @Test
        @DisplayName("sums the per-type rates and reports fully priced")
        void pricesAllTokenTypes() {
            RowPriceBasis basis = new RowPriceBasis(new BigDecimal("1.00"), new BigDecimal("2.00"), null, null);
            UsageStatsAggregator.PricedCost priced = UsageStatsAggregator.pricedCost(basis, 1_000L, 500L, null, null);

            assertThat(priced.priced()).isTrue();
            assertThat(priced.cost()).isEqualByComparingTo("0.002");
        }

        @Test
        @DisplayName("reports the priced part and flags unpriced when a non-zero input/output type has no snapshot")
        void unpricedWhenAnyTypeMissing() {
            RowPriceBasis basis = new RowPriceBasis(new BigDecimal("1.00"), null, null, null);
            UsageStatsAggregator.PricedCost priced = UsageStatsAggregator.pricedCost(basis, 1_000L, 500L, null, null);

            // Flagged, because 500 output tokens really could not be priced — but the
            // amount that IS known (1000 input at 1.00/M) is reported, not discarded:
            // the report books the same 0.001 for this row (docs/usage-accounting.md §6.1).
            assertThat(priced.priced()).isFalse();
            assertThat(priced.cost()).isEqualByComparingTo("0.001");
        }

        @Test
        @DisplayName("a partially priced row reports the same cost as the aggregate that summed it (#710)")
        void partiallyPricedRowAgreesWithTheAggregate() {
            // One row, one price basis: input priced at 2.00/M (1000 tokens → 2000
            // undivided), output unpriced (500 tokens). The SQL layer prices each SUM
            // through COALESCE(price, 0), so this row reaches GroupAccumulator.addUsage
            // as inputCost=2000, outputCost=0 and the group books 2000/1e6 = 0.002 —
            // the priced part, as docs/usage-accounting.md §6.1 requires.
            BigDecimal inputCost = new BigDecimal("2000");
            UsageStatsAggregator.UsageAggRow aggRow = new UsageStatsAggregator.UsageAggRow("g", "G", PRODUCT, MODEL,
                    CacheLevel.UPSTREAM, 1, new TokenBucket(1_000L, 500L, null, null, null, null, 1_500L, null),
                    inputCost, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    new UsageStatsAggregator.PricingGap(0, 500, 0, 0, 0, 0, 0, 1, 0, 0),
                    UsageStatsAggregator.UsageAggRow.Outcome.NONE);
            BigDecimal grouped = UsageStatsAggregator.aggregate("model", List.of(aggRow), List.of()).totals().cost()
                    .upstreamPaid();

            // The very same row as the detail endpoint prices it, from the same basis.
            UsageStatsAggregator.PricedCost detail = UsageStatsAggregator
                    .pricedCost(new RowPriceBasis(new BigDecimal("2.00"), null, null, null), 1_000L, 500L, 0L, 0L);

            assertThat(detail.priced()).isFalse();
            assertThat(grouped).isEqualByComparingTo("0.002");
            assertThat(detail.cost()).isEqualByComparingTo(grouped);
        }

        @Test
        @DisplayName("a cache dimension the row never used does not make it unpriced")
        void unusedCacheDimensionStaysPriced() {
            // Real vendors often publish no cache-write tariff (deepseek-flash on the demo
            // station is exactly this shape). A row with NO cache-creation tokens is still
            // fully priced: that dimension never took part in the calculation.
            RowPriceBasis basis = new RowPriceBasis(new BigDecimal("2.00"), new BigDecimal("8.00"), null, null);
            UsageStatsAggregator.PricedCost priced = UsageStatsAggregator.pricedCost(basis, 1_000L, 500L, 0L, 0L);

            assertThat(priced.priced()).isTrue();
            assertThat(priced.cost()).isEqualByComparingTo("0.006");
        }

        @Test
        @DisplayName("a cache dimension the row DID use, with no tariff, reports unpriced")
        void usedCacheDimensionWithoutTariffIsUnpriced() {
            // The other side of the same boundary, and the reason the rule is token-aware
            // rather than "cache dimensions do not count": 37 cache-creation tokens really
            // could not be priced, so saying "priced" would report an unknown as if it were
            // free — the summary flags it, and the detail row must agree (#710 vs #765).
            RowPriceBasis basis = new RowPriceBasis(new BigDecimal("2.00"), new BigDecimal("8.00"), null, null);
            UsageStatsAggregator.PricedCost priced = UsageStatsAggregator.pricedCost(basis, 1_000L, 500L, 0L, 37L);

            assertThat(priced.priced()).isFalse();
        }

        @Test
        @DisplayName("a row whose provider never reported usage is UNKNOWN, not a free fully-priced row")
        void missingUsageIsNotFree() {
            // All four NULLs with usageMissing=true mean "we do not know", not "zero
            // tokens were used". The four-arg form cannot tell them apart, so detail
            // views must pass the flag; otherwise the console prints ¥0.0000 with a
            // green marker for a request the provider charged for.
            UsageStatsAggregator.PricedCost missing = UsageStatsAggregator.pricedCost(RowPriceBasis.UNKNOWN, null, null,
                    null, null, true);

            assertThat(missing.priced()).isFalse();
            assertThat(missing.cost()).isEqualByComparingTo("0");

            // A real free row (counters present, all zero) stays priced.
            UsageStatsAggregator.PricedCost free = UsageStatsAggregator.pricedCost(RowPriceBasis.UNKNOWN, 0L, 0L, 0L,
                    0L, false);
            assertThat(free.priced()).isTrue();
        }

        @Test
        @DisplayName("a row with no tokens is trivially priced at zero")
        void zeroTokensIsPricedZero() {
            UsageStatsAggregator.PricedCost priced = UsageStatsAggregator.pricedCost(RowPriceBasis.UNKNOWN, null, null,
                    null, null);

            assertThat(priced.priced()).isTrue();
            assertThat(priced.cost()).isEqualByComparingTo("0");
        }

        @Test
        @DisplayName("per-call usage is priced without the /1e6, and an unpriced kind flags the row")
        void perCallUsageIsPricedUndivided() {
            RowPriceBasis basis = new RowPriceBasis(new BigDecimal("1.00"), null, null, null, new BigDecimal("2.00"),
                    null);
            UsageStatsAggregator.PricedCost priced = UsageStatsAggregator.pricedCost(basis, 1_000L, 0L, 0L, 0L, 3L, 0L,
                    false);

            // 1000 input tokens at 1.00/M = 0.001; 3 web searches at 2.00 = 6.00, not
            // 0.000006.
            assertThat(priced.cost()).isEqualByComparingTo("6.001");
            assertThat(priced.priced()).isTrue();

            UsageStatsAggregator.PricedCost unpricedFetch = UsageStatsAggregator.pricedCost(basis, 1_000L, 0L, 0L, 0L,
                    3L, 2L, false);
            assertThat(unpricedFetch.priced()).as("web fetch calls have no price").isFalse();
            // The known part is still reported, not discarded — the same rule as a
            // partially priced token row.
            assertThat(unpricedFetch.cost()).isEqualByComparingTo("6.001");
        }
    }

    @Nested
    @DisplayName("group identity (groupKey, label)")
    class GroupIdentity {

        @Test
        @DisplayName("the no-session group and the cache-hit group share a key but stay apart")
        void sameKeyDifferentLabelStaySeparate() {
            // The session dimension's two unattributed groups: usage rows without a
            // client session id and cache-hit rows both use the empty key. Keying the
            // merge on groupKey alone folded the hits into the no-session group (and
            // made the hit group vanish) whenever both existed.
            UsageStatsAggregator.UsageAggRow noSession = new UsageStatsAggregator.UsageAggRow("", "（无会话标识）", PRODUCT,
                    MODEL, CacheLevel.UPSTREAM, 1, null, INPUT_COST, OUTPUT_COST, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, UsageStatsAggregator.PricingGap.NONE, null);
            UsageStatsAggregator.HitAggRow hits = new UsageStatsAggregator.HitAggRow("", "缓存命中", PRODUCT, MODEL, 1, 1,
                    new TokenBucket(1_000L, 500L, null, null, null, null, 1_500L, null), INPUT_COST, OUTPUT_COST,
                    BigDecimal.ZERO, BigDecimal.ZERO, 0);

            UsageStatsAggregator.UsageSummary summary = UsageStatsAggregator.aggregate("session", List.of(noSession),
                    List.of(hits));

            assertThat(summary.groups()).extracting(UsageStatsAggregator.GroupSummary::label)
                    .containsExactlyInAnyOrder("（无会话标识）", "缓存命中");
            UsageStatsAggregator.GroupSummary unattributed = summary.groups().stream()
                    .filter(g -> g.label().equals("（无会话标识）")).findFirst().orElseThrow();
            UsageStatsAggregator.GroupSummary cacheHit = summary.groups().stream().filter(g -> g.label().equals("缓存命中"))
                    .findFirst().orElseThrow();
            assertThat(unattributed.requests().upstream()).isEqualTo(1);
            assertThat(unattributed.requests().l1Hit()).isZero();
            assertThat(cacheHit.requests().upstream()).isZero();
            assertThat(cacheHit.requests().l1Hit()).isEqualTo(1);
            assertThat(cacheHit.requests().l2Hit()).isEqualTo(1);
        }

        @Test
        @DisplayName("rows with the same key and label still fold into one group")
        void sameKeyAndLabelMerge() {
            UsageStatsAggregator.UsageAggRow a = new UsageStatsAggregator.UsageAggRow("s1", "s1", PRODUCT, MODEL,
                    CacheLevel.UPSTREAM, 1, null, INPUT_COST, OUTPUT_COST, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, UsageStatsAggregator.PricingGap.NONE, null);
            UsageStatsAggregator.UsageAggRow b = new UsageStatsAggregator.UsageAggRow("s1", "s1", PRODUCT, MODEL,
                    CacheLevel.UPSTREAM, 2, null, INPUT_COST, OUTPUT_COST, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, UsageStatsAggregator.PricingGap.NONE, null);

            UsageStatsAggregator.UsageSummary summary = UsageStatsAggregator.aggregate("session", List.of(a, b),
                    List.of());

            assertThat(summary.groups()).hasSize(1);
            assertThat(summary.groups().get(0).requests().upstream()).isEqualTo(3);
        }
    }
}
