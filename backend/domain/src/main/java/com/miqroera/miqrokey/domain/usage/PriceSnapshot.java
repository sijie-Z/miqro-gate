package com.miqroera.miqrokey.domain.usage;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Unit price per million tokens for a (product, model, token type) triple.
 *
 * <p>
 * Not tenant-scoped: prices belong to the global provider product catalog. The
 * latest {@code effective_from} at or before an event's occurrence is applied
 * for cost computation (see {@code UsageStatsAggregator}).
 * </p>
 *
 * <p>
 * <b>Tiers (#1299).</b> {@code tierFromTokens} / {@code tierToTokens} describe
 * the volume band this row prices. Both null means a flat price — the shape
 * every row had before V79, so existing data and callers are unaffected.
 * {@code tierFromTokens} is inclusive, {@code tierToTokens} exclusive (the same
 * left-closed right-open convention as the usage windows in V8); a null
 * {@code tierToTokens} means the band has no upper bound.
 * </p>
 *
 * <p>
 * ⚠️ The cumulative volume used to pick a band is what <em>this gateway</em>
 * observed for the billing window, not the provider's own meter. Providers may
 * aggregate by calendar month, by contract period, or by something else, so a
 * tiered price yields an <em>estimate</em>; the usage API's
 * {@code pricingStatus} carries that caveat.
 * </p>
 */
public record PriceSnapshot(UUID id, UUID providerProductId, String modelId, PriceTokenType tokenType, String currency,
        BigDecimal unitPrice, Instant effectiveFrom, String source, UUID createdBy, Instant createdAt,
        Long tierFromTokens, Long tierToTokens) {

    /**
     * Convenience for the flat-price shape every pre-V79 row and most new rows use.
     */
    public PriceSnapshot(UUID id, UUID providerProductId, String modelId, PriceTokenType tokenType, String currency,
            BigDecimal unitPrice, Instant effectiveFrom, String source, UUID createdBy, Instant createdAt) {
        this(id, providerProductId, modelId, tokenType, currency, unitPrice, effectiveFrom, source, createdBy,
                createdAt, null, null);
    }

    /** True when this row prices the whole volume range (no band defined). */
    public boolean isFlat() {
        return tierFromTokens == null && tierToTokens == null;
    }

    /**
     * Whether {@code cumulativeTokens} falls in this row's band. A flat row always
     * matches, so it remains the fallback when a caller has no volume to band on.
     */
    public boolean coversVolume(long cumulativeTokens) {
        if (isFlat()) {
            return true;
        }
        if (cumulativeTokens < tierFromTokens) {
            return false;
        }
        return tierToTokens == null || cumulativeTokens < tierToTokens;
    }
}
