package com.miqroera.miqrokey.controlplane.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One unit-price snapshot (api-contract §5.9): a price for a (product, model,
 * dimension) triple. Snapshots are immutable; the latest {@code effectiveFrom}
 * before a request applies to its cost.
 *
 * <p>
 * {@code priceUnit} is the unit of {@code unitPrice}:
 * {@code PER_MILLION_TOKENS} for the four token dimensions, {@code PER_CALL}
 * for the two per-invocation dimensions (ADR-0028). The service derives it from
 * {@code priceDimension}; clients never send it. {@code modelId = "*"} means
 * the row applies to every model of the product (only per-call rows may carry
 * it).
 * </p>
 *
 * <p>
 * {@code tierFromTokens} / {@code tierToTokens} (#1498) are the volume band
 * this row prices: lower bound inclusive, upper bound exclusive, null upper
 * bound meaning unbounded. Both null is a flat price — the shape every pre-V79
 * row and every per-call row has, so clients can keep ignoring the fields.
 * </p>
 */
public record PriceSnapshotView(UUID id, UUID providerProductId, String modelId, String priceDimension,
        String priceUnit, String currency, BigDecimal unitPrice, Instant effectiveFrom, String source, UUID createdBy,
        Instant createdAt, Long tierFromTokens, Long tierToTokens) {
}
