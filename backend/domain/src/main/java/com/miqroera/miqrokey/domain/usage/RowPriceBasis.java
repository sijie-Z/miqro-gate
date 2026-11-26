package com.miqroera.miqrokey.domain.usage;

import java.math.BigDecimal;

/**
 * The unit prices one usage row is priced with (#710 / F21-A, extended by
 * ADR-0028 D8).
 *
 * <p>
 * The basis is <b>the row's own frozen price, falling back to the price in
 * force at that row's {@code occurred_at}</b> — the single rule stated in
 * {@code docs/usage-accounting.md} §6. The repository materialises it as
 * {@code COALESCE(usage_event.price_*, <as-of price_snapshot>)} via
 * {@code PriceSnapshotSql}, which is what keeps the detail list and the
 * aggregates from drifting apart: both read the same expression, so a price
 * published later cannot move either.
 * </p>
 *
 * <p>
 * A {@code null} component means "no price was known for that dimension" — a
 * different fact from a zero unit price, and the two must not be conflated
 * (docs/usage-accounting.md §6.2). A row with a null price for a dimension it
 * actually used is reported as 未定价 rather than valued at 0.
 * </p>
 *
 * <p>
 * The four token components are per <b>million tokens</b>; the two per-call
 * components are per <b>invocation</b> (ADR-0028). Mixing the two units in one
 * arithmetic is exactly the bug this split exists to prevent.
 * </p>
 *
 * @param input
 *            price per million input tokens, null when no price was known
 * @param output
 *            price per million output tokens, null when no price was known
 * @param cacheRead
 *            price per million cache-read tokens, null when no price was known
 * @param cacheCreation
 *            price per million cache-creation tokens, null when no price was
 *            known
 * @param webSearch
 *            price per web-search call, null when no price was known
 * @param webFetch
 *            price per web-fetch call, null when no price was known
 */
public record RowPriceBasis(BigDecimal input, BigDecimal output, BigDecimal cacheRead, BigDecimal cacheCreation,
        BigDecimal webSearch, BigDecimal webFetch) {

    /** A row for which no price was known on any dimension. */
    public static final RowPriceBasis UNKNOWN = new RowPriceBasis(null, null, null, null, null, null);

    /**
     * A basis without per-call prices — the shape callers that only model token
     * dimensions still use. Kept explicit so "per-call not known" is null, never a
     * zero.
     */
    public RowPriceBasis(BigDecimal input, BigDecimal output, BigDecimal cacheRead, BigDecimal cacheCreation) {
        this(input, output, cacheRead, cacheCreation, null, null);
    }

    /** Unit price for one dimension, or null when this row has no price for it. */
    public BigDecimal unitPrice(PriceDimension type) {
        return switch (type) {
            case INPUT -> input;
            case OUTPUT -> output;
            case CACHE_READ -> cacheRead;
            case CACHE_CREATION -> cacheCreation;
            case WEB_SEARCH_CALL -> webSearch;
            case WEB_FETCH_CALL -> webFetch;
        };
    }
}
