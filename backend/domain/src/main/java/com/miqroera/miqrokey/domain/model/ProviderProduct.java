package com.miqroera.miqrokey.domain.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A product under a provider with specific protocol, auth, and billing rules.
 *
 * <p>
 * ADR-0032 splits products into two isolated trust tiers:
 * {@link ProductTrustTier#OFFICIAL_SIGNED} ({@code tenantId == null}, immutable
 * offline-Ed25519 baseline) and {@link ProductTrustTier#TENANT_CUSTOM}
 * ({@code tenantId != null}, {@code productCode} prefixed {@code custom:}).
 * </p>
 */
public record ProviderProduct(UUID id, UUID providerId, String productCode, String displayName, BillingMode billingMode,
        PlanScope planScope, CredentialTopology credentialTopology, QuotaTopology quotaTopology,
        String supportedWireProtocols, String baseUrlTemplates, String authScheme, String modelCatalogStrategy,
        String planStatusStrategy, BalanceAuthority balanceAuthority, ImplementationStatus implementationStatus,
        String catalogVersion, long version, Instant createdAt, Instant updatedAt, ProductTrustTier trustTier,
        UUID tenantId, String status) {

    public ProviderProduct {
        trustTier = trustTier == null ? ProductTrustTier.OFFICIAL_SIGNED : trustTier;
        status = status == null || status.isBlank() ? "ACTIVE" : status;
    }

    /** Compatibility constructor for OFFICIAL_SIGNED products (pre-ADR-0032). */
    public ProviderProduct(UUID id, UUID providerId, String productCode, String displayName, BillingMode billingMode,
            PlanScope planScope, CredentialTopology credentialTopology, QuotaTopology quotaTopology,
            String supportedWireProtocols, String baseUrlTemplates, String authScheme, String modelCatalogStrategy,
            String planStatusStrategy, BalanceAuthority balanceAuthority, ImplementationStatus implementationStatus,
            String catalogVersion, long version, Instant createdAt, Instant updatedAt) {
        this(id, providerId, productCode, displayName, billingMode, planScope, credentialTopology, quotaTopology,
                supportedWireProtocols, baseUrlTemplates, authScheme, modelCatalogStrategy, planStatusStrategy,
                balanceAuthority, implementationStatus, catalogVersion, version, createdAt, updatedAt,
                ProductTrustTier.OFFICIAL_SIGNED, null, "ACTIVE");
    }
}
