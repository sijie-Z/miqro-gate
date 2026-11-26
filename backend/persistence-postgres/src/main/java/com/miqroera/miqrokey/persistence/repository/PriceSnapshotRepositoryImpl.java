package com.miqroera.miqrokey.persistence.repository;

import com.miqroera.miqrokey.domain.usage.PriceSnapshot;
import com.miqroera.miqrokey.domain.usage.PriceDimension;
import com.miqroera.miqrokey.domain.repository.PriceSnapshotRepository;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@Transactional(readOnly = true)
public class PriceSnapshotRepositoryImpl implements PriceSnapshotRepository {

    private static final RowMapper<PriceSnapshot> ROW_MAPPER = (rs, rowNum) -> new PriceSnapshot(
            (UUID) rs.getObject("id"), (UUID) rs.getObject("provider_product_id"), rs.getString("model_id"),
            PriceDimension.valueOf(rs.getString("price_dimension")), rs.getString("currency"),
            rs.getString("price_unit"), rs.getBigDecimal("unit_price"), rs.getTimestamp("effective_from").toInstant(),
            rs.getString("source"), (UUID) rs.getObject("created_by"), rs.getTimestamp("created_at").toInstant(),
            rs.getObject("tier_from_tokens", Long.class), rs.getObject("tier_to_tokens", Long.class));

    private final NamedParameterJdbcTemplate jdbc;

    public PriceSnapshotRepositoryImpl(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public PriceSnapshot insert(PriceSnapshot snapshot) {
        jdbc.update("""
                INSERT INTO price_snapshot (id, provider_product_id, model_id, price_dimension, price_unit,
                    currency, unit_price, effective_from, source, created_by, created_at,
                    tier_from_tokens, tier_to_tokens)
                VALUES (:id, :providerProductId, :modelId, :priceDimension, :priceUnit,
                    :currency, :unitPrice, :effectiveFrom, :source, :createdBy, :createdAt,
                    :tierFromTokens, :tierToTokens)
                """, new MapSqlParameterSource().addValue("id", snapshot.id())
                .addValue("providerProductId", snapshot.providerProductId()).addValue("modelId", snapshot.modelId())
                .addValue("priceDimension", snapshot.priceDimension().name())
                .addValue("priceUnit", snapshot.priceUnit()).addValue("currency", snapshot.currency())
                .addValue("unitPrice", snapshot.unitPrice())
                .addValue("effectiveFrom", Timestamp.from(snapshot.effectiveFrom()))
                .addValue("source", snapshot.source()).addValue("createdBy", snapshot.createdBy())
                .addValue("createdAt", Timestamp.from(snapshot.createdAt()))
                .addValue("tierFromTokens", snapshot.tierFromTokens())
                .addValue("tierToTokens", snapshot.tierToTokens()));
        return snapshot;
    }

    @Override
    public Optional<PriceSnapshot> findLatestAt(UUID providerProductId, String modelId, PriceDimension priceDimension,
            Instant at) {
        try {
            return Optional.ofNullable(jdbc.queryForObject("""
                    SELECT * FROM price_snapshot
                    WHERE provider_product_id = :productId AND model_id IN (:modelId, '*')
                      AND price_dimension = :priceDimension
                      AND effective_from <= :at
                    -- An exact model match outranks the product-level wildcard (ADR-0028
                    -- D2), even when the wildcard row is newer. The id tie-break then
                    -- decides among rows of equal specificity: with effective_from alone,
                    -- two rows sharing a timestamp left the winner to the database, so the
                    -- same historical replay could resolve to different prices (#710).
                    ORDER BY (model_id = :modelId) DESC, effective_from DESC, id DESC LIMIT 1
                    """,
                    new MapSqlParameterSource().addValue("productId", providerProductId).addValue("modelId", modelId)
                            .addValue("priceDimension", priceDimension.name()).addValue("at", Timestamp.from(at)),
                    ROW_MAPPER));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * Band-aware lookup for token dimensions (#1299).
     *
     * <p>
     * Wildcard matching (ADR-0028 D2) is deliberately absent here: V83 only allows
     * {@code model_id = '*'} on per-call dimensions, and per-call rows are always
     * flat, so a wildcard row can never be selected by token-volume band selection.
     * Token dimensions still require a concrete model; adding {@code IN (:modelId,
     * '*')} would be a branch the current schema cannot reach.
     * </p>
     */
    @Override
    public Optional<PriceSnapshot> findLatestAt(UUID providerProductId, String modelId, PriceDimension priceDimension,
            Instant at, long cumulativeTokens) {
        // Band selection (#1299): among the rows effective at `at`, keep the ones
        // whose band covers the observed volume; a flat row (both tier columns
        // NULL) always covers. Ordering picks the most specific band first — a
        // banded row wins over a flat one at the same effective_from, and among
        // bands the higher lower-bound wins — then falls back to the usual
        // newest-effictive/id tie-break.
        //
        // When no row covers the volume and none is flat, this returns empty
        // rather than guessing a neighbouring band: a price that does not define
        // the volume it is asked about is not a price for it (the caller records
        // the usage as unpriced, which is what #766 already does for "no price").
        try {
            return Optional.ofNullable(jdbc.queryForObject("""
                    SELECT * FROM price_snapshot
                    WHERE provider_product_id = :productId AND model_id = :modelId
                      AND price_dimension = :priceDimension
                      AND effective_from <= :at
                      AND (tier_from_tokens IS NULL
                           OR (tier_from_tokens <= :cumulative
                               AND (tier_to_tokens IS NULL OR :cumulative < tier_to_tokens)))
                    ORDER BY effective_from DESC,
                             (tier_from_tokens IS NULL),     -- false (banded) sorts first
                             tier_from_tokens DESC NULLS LAST,
                             id DESC
                    LIMIT 1
                    """,
                    new MapSqlParameterSource().addValue("productId", providerProductId).addValue("modelId", modelId)
                            .addValue("priceDimension", priceDimension.name()).addValue("at", Timestamp.from(at))
                            .addValue("cumulative", cumulativeTokens),
                    ROW_MAPPER));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<PriceSnapshot> findAllLatestAt(Instant at) {
        // Latest effective price per (product, model, price dimension). "Latest" is
        // ordered by
        // (effective_from, id) — the id tie-break is load-bearing: the previous
        // MAX(effective_from)-join returned *every* row sharing the max timestamp, and
        // the
        // caller folds them into a map, so the winner was whatever the database
        // happened to
        // return last. That made the same window price differently between runs (#710).
        //
        // Expressed as "no strictly greater candidate exists" rather than DISTINCT ON,
        // so the
        // statement stays portable (the previous author kept it H2-friendly for the
        // same reason).
        return jdbc.query("""
                SELECT p.*
                FROM price_snapshot p
                WHERE p.effective_from <= :at
                  AND NOT EXISTS (SELECT 1 FROM price_snapshot p2
                                  WHERE p2.provider_product_id = p.provider_product_id
                                    AND p2.model_id = p.model_id
                                    AND p2.price_dimension = p.price_dimension
                                    AND p2.effective_from <= :at
                                    AND (p2.effective_from > p.effective_from
                                         OR (p2.effective_from = p.effective_from AND p2.id > p.id)))
                ORDER BY p.provider_product_id, p.model_id, p.price_dimension
                """, new MapSqlParameterSource("at", Timestamp.from(at)), ROW_MAPPER);
    }
}
