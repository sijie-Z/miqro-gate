-- ============================================================================
-- V89: Dual-trust provider catalog (ADR-0032)
--
-- Track 1 (OFFICIAL_SIGNED): global, immutable offline-Ed25519 baseline
--   - tenant_id IS NULL
--   - CatalogSeedService owns ONLY trust_tier = 'OFFICIAL_SIGNED' rows
--
-- Track 2 (TENANT_CUSTOM): SYSTEM_ADMIN-managed private upstream endpoints
--   - tenant_id IS NOT NULL (isolated per tenant)
--   - product_code MUST use the reserved 'custom:' namespace
--   - Managed only when MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED=true (default false)
-- ============================================================================

ALTER TABLE provider_products
    ADD COLUMN trust_tier varchar(32) NOT NULL DEFAULT 'OFFICIAL_SIGNED',
    ADD COLUMN tenant_id  uuid REFERENCES tenants (id) ON DELETE RESTRICT,
    ADD COLUMN status     varchar(32) NOT NULL DEFAULT 'ACTIVE';

ALTER TABLE provider_products
    ADD CONSTRAINT chk_provider_products_trust_tier
        CHECK (trust_tier IN ('OFFICIAL_SIGNED', 'TENANT_CUSTOM')),
    ADD CONSTRAINT chk_provider_products_status
        CHECK (status IN ('ACTIVE', 'DISABLED')),
    ADD CONSTRAINT chk_provider_products_trust_tenant_scope
        CHECK ((trust_tier = 'OFFICIAL_SIGNED' AND tenant_id IS NULL)
            OR (trust_tier = 'TENANT_CUSTOM' AND tenant_id IS NOT NULL)),
    ADD CONSTRAINT chk_provider_products_custom_code_prefix
        CHECK (trust_tier <> 'TENANT_CUSTOM' OR product_code LIKE 'custom:%');

CREATE INDEX idx_provider_products_tenant_id
    ON provider_products (tenant_id)
    WHERE tenant_id IS NOT NULL;

COMMENT ON COLUMN provider_products.trust_tier IS
    'OFFICIAL_SIGNED (immutable offline-Ed25519 baseline) or TENANT_CUSTOM (ADR-0032 admin-managed private endpoint).';
COMMENT ON COLUMN provider_products.tenant_id IS
    'NULL for OFFICIAL_SIGNED products; owning tenant UUID for TENANT_CUSTOM products.';
COMMENT ON COLUMN provider_products.status IS
    'ACTIVE or DISABLED; DISABLED TENANT_CUSTOM products are excluded from gateway route snapshots.';
