-- ============================================================================
-- V91: Read-only MCP tool gateway cache policy (ADR-0031 D6)
--
-- Default OFF everywhere: existing and newly registered tools default to
-- cacheable_read_only = false and cache_ttl_seconds = 0. Global gateway
-- switch (MIQROKEY_GATEWAY_MCP_CACHE_ENABLED) also defaults to false.
-- ============================================================================

ALTER TABLE mcp_tools
    ADD COLUMN cacheable_read_only boolean NOT NULL DEFAULT false,
    ADD COLUMN cache_ttl_seconds   integer NOT NULL DEFAULT 0;

ALTER TABLE mcp_tools
    ADD CONSTRAINT chk_mcp_tools_cache_ttl_range
        CHECK (cache_ttl_seconds >= 0 AND cache_ttl_seconds <= 86400),
    ADD CONSTRAINT chk_mcp_tools_cache_read_only_requires_ttl
        CHECK (NOT cacheable_read_only OR cache_ttl_seconds > 0);

COMMENT ON COLUMN mcp_tools.cacheable_read_only IS
    'Explicit admin attestation that the tool is side-effect-free and safe for short-TTL in-memory gateway caching (ADR-0031 D6).';
COMMENT ON COLUMN mcp_tools.cache_ttl_seconds IS
    'In-memory gateway cache TTL in seconds (1..86400 when cacheable_read_only=true; 0 when disabled).';
