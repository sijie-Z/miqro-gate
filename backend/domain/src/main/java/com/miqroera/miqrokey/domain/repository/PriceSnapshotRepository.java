package com.miqroera.miqrokey.domain.repository;

import com.miqroera.miqrokey.domain.usage.PriceSnapshot;
import com.miqroera.miqrokey.domain.usage.PriceDimension;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Repository for {@link PriceSnapshot} — manual/official unit prices for the
 * global provider product catalog (not tenant-scoped). {@code unit_price} means
 * whatever {@code price_unit} says (per million tokens or per call, ADR-0028).
 */
public interface PriceSnapshotRepository {

    PriceSnapshot insert(PriceSnapshot snapshot);

    /**
     * The latest price effective at or before {@code at} for a (product, model,
     * price dimension) triple, if one exists.
     */
    Optional<PriceSnapshot> findLatestAt(UUID providerProductId, String modelId, PriceDimension priceDimension,
            Instant at);

    /**
     * The latest price effective at or before {@code at} whose tier band covers
     * {@code cumulativeTokens} (#1299). Falls back to a flat row when one exists,
     * so callers that know the volume get the right band and callers that do not
     * still resolve to the same price they did before tiers existed.
     *
     * <p>
     * {@code cumulativeTokens} is the volume this gateway observed for the billing
     * window, which is an approximation of the provider's own meter — see
     * {@link PriceSnapshot} for why that makes a tiered price an estimate.
     * </p>
     */
    Optional<PriceSnapshot> findLatestAt(UUID providerProductId, String modelId, PriceDimension priceDimension,
            Instant at, long cumulativeTokens);

    /**
     * Every product's latest price effective at or before {@code at}, one row per
     * (product, model, price dimension). The catalog is small (single tenant,
     * dozens of products), so a full sweep is cheap and lets the usage aggregator
     * build its price map in one call.
     */
    List<PriceSnapshot> findAllLatestAt(Instant at);
}
