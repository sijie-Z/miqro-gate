package com.miqroera.miqrokey.persistence.repository;

import com.miqroera.miqrokey.domain.usage.PriceDimension;

/**
 * The as-of price expression used by the read-side cost aggregates (#710 /
 * F21-A).
 *
 * <p>
 * The repository's point lookup ({@code PriceSnapshotRepositoryImpl}) and the
 * historical backfill ({@code UsagePriceBackfillService}) express the same rule
 * in their own SQL, because they also carry tier/band selection the aggregates
 * do not need. The tie-break ({@code effective_from DESC, id DESC}) must be the
 * same in all of them; getting it wrong in one place is exactly how a replay
 * stops being reproducible. Round-trip tests compare this helper's verdict
 * against the repository's for the same rows — the test, not a comment, is what
 * keeps them honest.
 * </p>
 */
public final class PriceSnapshotSql {

    private PriceSnapshotSql() {
    }

    /**
     * Scalar subquery: the unit price in force for one price dimension at a given
     * instant.
     *
     * <p>
     * A row matches when its {@code model_id} is either the requested model or the
     * product-level wildcard {@code '*'} (ADR-0028 D2). An exact model match always
     * outranks the wildcard, even a wildcard row that became effective later;
     * {@code effective_from DESC, id DESC} still decides among rows of equal
     * specificity. Under the V83 CHECK constraints exact and wildcard rows cannot
     * coexist for one dimension — token dimensions must name a concrete model and
     * per-call dimensions must be {@code '*'}; the preference is the deterministic
     * rule to apply if a future schema relaxes that, not a live choice today.
     * </p>
     *
     * <p>
     * Returns at most one row, and {@code NULL} when no price was in force yet —
     * callers must treat that as "unpriced", never as zero.
     * </p>
     */
    public static String asOfUnitPrice(PriceDimension type, String productExpr, String modelExpr, String atExpr) {
        return "(SELECT ps.unit_price FROM price_snapshot ps" + " WHERE ps.provider_product_id = " + productExpr
                + " AND ps.model_id IN (" + modelExpr + ", '*') AND ps.price_dimension = '" + type.name() + "'"
                + " AND ps.effective_from <= " + atExpr + " ORDER BY (ps.model_id = " + modelExpr
                + ") DESC, ps.effective_from DESC, ps.id DESC LIMIT 1)";
    }

    /**
     * The price to charge for one token dimension: the row's own frozen price when
     * it has one, otherwise the price in force at that row's instant.
     *
     * <p>
     * The frozen column is preferred because it is immune to <em>both</em> later
     * price additions and edits of historical price rows, whereas the as-of lookup
     * only survives the former. Un-backfilled rows therefore fall back to a value
     * that is correct today but could still move if someone rewrote history — which
     * is why the backfill runs before the reads are switched over.
     * </p>
     */
    public static String frozenOrAsOf(String frozenPriceColumn, PriceDimension type, String productExpr,
            String modelExpr, String atExpr) {
        return "COALESCE(" + frozenPriceColumn + ", " + asOfUnitPrice(type, productExpr, modelExpr, atExpr) + ")";
    }
}
