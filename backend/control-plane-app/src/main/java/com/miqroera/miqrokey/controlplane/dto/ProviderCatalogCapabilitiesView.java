package com.miqroera.miqrokey.controlplane.dto;

import java.util.List;

/**
 * Capability summary returned by
 * {@code GET /api/v1/admin/provider-products/capabilities} (ADR-0032).
 */
public record ProviderCatalogCapabilitiesView(boolean customProductsEnabled, List<String> allowedProtocols) {
}
