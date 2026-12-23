package com.miqroera.miqrokey.controlplane.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Deployment-level kill switch for ADR-0032 Track 2 ({@code TENANT_CUSTOM}
 * private upstream products).
 *
 * <p>
 * Defaults to {@code false}: all write endpoints fail closed with
 * {@code 403 CUSTOM_PRODUCTS_DISABLED} unless the operator explicitly opts in
 * via {@code MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED=true}.
 * </p>
 */
@ConfigurationProperties(prefix = "miqrokey.catalog.custom-products")
public class CustomCatalogProperties {

    private boolean enabled = false;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}
