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
import java.util.UUID;

/**
 * Admin unit-price catalog (api-contract §5.9): per (product, model, token
 * type) price per one million tokens. Prices are immutable snapshots — edits
 * append a new snapshot so historical cost computation is never recomputed
 * (mirrors the upstream console semantics: "修改不追溯").
 */
@Service
public class AdminPriceService {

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
    public PriceSnapshotView create(UUID tenantId, UUID productId, String modelId, String tokenType, String currency,
            BigDecimal unitPrice, String source, Long tierFromTokens, Long tierToTokens, UUID createdBy) {
        if (productRepository.findById(productId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "供应商产品不存在。");
        }
        final PriceDimension type;
        try {
            type = PriceDimension.valueOf(tokenType);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID", "tokenType 非法。");
        }
        validateTier(tierFromTokens, tierToTokens);
        var snapshot = priceRepository.insert(new PriceSnapshot(UUID.randomUUID(), productId, modelId, type, currency,
                unitPrice, Instant.now(), source, createdBy, Instant.now(), tierFromTokens, tierToTokens));
        auditService.record(tenantId, createdBy, "PRICE_CREATE", "PRICE_SNAPSHOT", snapshot.id(),
                AuditSummaries.summary("product", productId, "model", modelId, "tokenType", type), null);
        return toView(snapshot);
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
                s.currency(), s.unitPrice(), s.effectiveFrom(), s.source(), s.createdBy(), s.createdAt(),
                s.tierFromTokens(), s.tierToTokens());
    }
}
