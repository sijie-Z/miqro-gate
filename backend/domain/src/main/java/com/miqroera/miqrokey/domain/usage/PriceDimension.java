package com.miqroera.miqrokey.domain.usage;

/**
 * A priced dimension in the cost model (ADR-0028, renamed from the former
 * {@code PriceTokenType} in V83).
 *
 * <p>
 * The four token dimensions are priced per million tokens. The two per-call
 * dimensions are priced per invocation and only ever appear on product-level
 * wildcard rows ({@code model_id = '*'}); V83's CHECK constraints enforce both
 * the unit/dimension pairing and the wildcard pairing.
 * </p>
 */
public enum PriceDimension {
    INPUT, OUTPUT, CACHE_READ, CACHE_CREATION, WEB_SEARCH_CALL, WEB_FETCH_CALL;

    /**
     * Whether this dimension is priced per invocation (the two {@code *_CALL}
     * values) rather than per million tokens.
     */
    public boolean isPerCall() {
        return this == WEB_SEARCH_CALL || this == WEB_FETCH_CALL;
    }

    /**
     * The only unit V83 allows for this dimension (ADR-0028 D1). The database CHECK
     * constraints encode the same pairing, but the service derives the value here
     * so no caller can supply a contradicting unit.
     */
    public String priceUnit() {
        return isPerCall() ? PriceSnapshot.PER_CALL : PriceSnapshot.PER_MILLION_TOKENS;
    }
}
