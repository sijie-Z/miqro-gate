package com.miqroera.miqrokey.domain.model;

/**
 * Trust tier of a {@code provider_products} row (ADR-0032).
 *
 * <ul>
 * <li>{@link #OFFICIAL_SIGNED}: immutable baseline seeded from the offline
 * Ed25519-signed {@code provider-catalog.json}; never writable by admin
 * APIs.</li>
 * <li>{@link #TENANT_CUSTOM}: tenant-scoped private upstream endpoint managed
 * exclusively by {@code SYSTEM_ADMIN} when
 * {@code miqrokey.catalog.custom-products.enabled=true} (default
 * {@code false}).</li>
 * </ul>
 */
public enum ProductTrustTier {
    OFFICIAL_SIGNED, TENANT_CUSTOM
}
