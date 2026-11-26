package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.dto.PriceSnapshotView;
import com.miqroera.miqrokey.domain.service.AuditService;
import com.miqroera.miqrokey.domain.repository.PriceSnapshotRepository;
import com.miqroera.miqrokey.domain.repository.ProviderProductRepository;
import com.miqroera.miqrokey.domain.usage.PriceSnapshot;
import com.miqroera.miqrokey.domain.usage.PriceDimension;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Admin unit-price catalog (api-contract §5.9): per (product, model, price
 * dimension) unit prices, immutable snapshots. Edits append a new snapshot so
 * historical cost computation is never recomputed (mirrors the upstream console
 * semantics: "修改不追溯").
 *
 * <p>
 * The service owns every rule the database CHECK constraints also encode, so a
 * rejected input surfaces as {@code 400 PARAM_INVALID} instead of a 409/500
 * from a constraint violation: the unit is derived from the dimension, per-call
 * rows are product-level MANUAL flat prices, token rows name a concrete model,
 * and one product never carries two currencies at once (ADR-0028 D1/D6/D7).
 * </p>
 */
@Service
public class AdminPriceService {

    private static final Set<String> SOURCES = Set.of("MANUAL", "OFFICIAL", "ESTIMATED");

    private final PriceSnapshotRepository priceRepository;
    private final ProviderProductRepository productRepository;
    private final AuditService auditService;

    public AdminPriceService(PriceSnapshotRepository priceRepository, ProviderProductRepository productRepository,
            AuditService auditService) {
        this.priceRepository = priceRepository;
        this.productRepository = productRepository;
        this.auditService = auditService;
    }

    public List<PriceSnapshotView> listLatest() {
        return priceRepository.findAllLatestAt(Instant.now()).stream().map(AdminPriceService::toView).toList();
    }

    @Transactional
    public PriceSnapshotView create(UUID tenantId, UUID productId, String modelId, String priceDimension,
            String currency, BigDecimal unitPrice, String source, Long tierFromTokens, Long tierToTokens,
            UUID createdBy) {
        if (productRepository.findById(productId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "供应商产品不存在。");
        }
        final PriceDimension dimension;
        try {
            dimension = PriceDimension.valueOf(priceDimension);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "priceDimension 非法。");
        }
        // The column CHECK enumerates the same values; validating here keeps an
        // unknown source a 400 instead of a constraint violation.
        if (source == null || !SOURCES.contains(source)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "source 非法：只允许 MANUAL、OFFICIAL、ESTIMATED。");
        }
        validateDimensionShape(dimension, modelId, source, tierFromTokens, tierToTokens);

        Instant now = Instant.now();
        validateSingleCurrency(productId, modelId, currency, priceRepository.findAllLatestAt(now));

        var snapshot = priceRepository.insert(new PriceSnapshot(UUID.randomUUID(), productId, modelId, dimension,
                currency, dimension.priceUnit(), unitPrice, now, source, createdBy, now, tierFromTokens, tierToTokens));
        auditService.record(tenantId, createdBy, "PRICE_CREATE", "PRICE_SNAPSHOT", snapshot.id(),
                AuditSummaries.summary("product", productId, "model", modelId, "priceDimension", dimension), null);
        return toView(snapshot);
    }

    /**
     * ADR-0028 D1/D7 shape rules. Per-call dimensions are product-level wildcard
     * rows, priced manually and flat; token dimensions must name a concrete model
     * and may carry a tier band.
     */
    private static void validateDimensionShape(PriceDimension dimension, String modelId, String source,
            Long tierFromTokens, Long tierToTokens) {
        if (modelId == null || modelId.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "modelId 必填。");
        }
        if (dimension.isPerCall()) {
            if (!"*".equals(modelId)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID",
                        "按次维度（" + dimension + "）是产品级价格，modelId 必须是 '*'。");
            }
            if (!"MANUAL".equals(source)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID",
                        "按次维度（" + dimension + "）只允许 source=MANUAL：同步与估算没有按次报价事实。");
            }
            if (tierFromTokens != null || tierToTokens != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID",
                        "按次维度（" + dimension + "）必须是平坦价，不接受 tierFromTokens/tierToTokens。");
            }
            return;
        }
        if ("*".equals(modelId)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID",
                    "token 维度（" + dimension + "）必须指定具体模型，modelId 不能为 '*'。");
        }
        validateTier(tierFromTokens, tierToTokens);
    }

    /**
     * ADR-0028 D6: one row has one {@code price_currency}, so every price that
     * could be frozen into the same usage row must agree on the currency. The
     * comparison set is exactly the ADR's: a concrete row checks the product's rows
     * for the same model plus the product's wildcard row; a wildcard row checks
     * every effective row of the product. A disagreement is rejected instead of
     * being resolved by a made-up exchange rate.
     */
    private static void validateSingleCurrency(UUID productId, String modelId, String currency,
            List<PriceSnapshot> effective) {
        if (currency == null || currency.isBlank()) {
            return;
        }
        for (PriceSnapshot row : effective) {
            if (!productId.equals(row.providerProductId())) {
                continue;
            }
            boolean inComparisonSet = "*".equals(modelId) || modelId.equals(row.modelId()) || "*".equals(row.modelId());
            if (inComparisonSet && row.currency() != null && !currency.equalsIgnoreCase(row.currency())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID",
                        "币种不一致：新行币种为 " + currency + "，同一产品当前生效价目中已有 " + row.currency() + "（model=" + row.modelId()
                                + "，dimension=" + row.priceDimension() + "）。同一产品在同一时点只允许单一币种，请先完成整产品换币。");
            }
        }
    }

    /**
     * Tier validation (#1498): a band needs a lower bound, the lower bound is
     * non-negative, and an upper bound must sit strictly above it (the band is
     * left-closed right-open, so {@code to == from} would be empty). Rejecting an
     * upper bound with no lower one is deliberate rather than lenient: "0..N" and
     * "N..∞" are different price rules, and guessing which was meant would price
     * volume with the wrong band — the same silent-wrong-number failure V79 exists
     * to remove.
     */
    private static void validateTier(Long tierFromTokens, Long tierToTokens) {
        if (tierFromTokens == null && tierToTokens == null) {
            return;
        }
        if (tierFromTokens == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID",
                    "tierFromTokens 缺失：档位必须同时给出下界（含）；仅给上界无法确定档位起点。");
        }
        if (tierFromTokens < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "tierFromTokens 必须 >= 0。");
        }
        if (tierToTokens != null && tierToTokens <= tierFromTokens) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "tierToTokens 必须大于 tierFromTokens。");
        }
    }

    private static PriceSnapshotView toView(PriceSnapshot s) {
        return new PriceSnapshotView(s.id(), s.providerProductId(), s.modelId(), s.priceDimension().name(),
                s.priceUnit(), s.currency(), s.unitPrice(), s.effectiveFrom(), s.source(), s.createdBy(), s.createdAt(),
                s.tierFromTokens(), s.tierToTokens());
    }
}
