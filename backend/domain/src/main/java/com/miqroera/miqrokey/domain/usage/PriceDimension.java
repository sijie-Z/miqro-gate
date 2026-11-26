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
    INPUT, OUTPUT, CACHE_READ, CACHE_CREATION, WEB_SEARCH_CALL, WEB_FETCH_CALL
}
