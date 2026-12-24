-- ============================================================================
-- V90: Zero-content 4-segment cache-bust fingerprints (ADR-0031 D3)
--
-- Compliance baseline (docs/security.md §7.1):
--   - Opt-in only (MIQROKEY_GATEWAY_CACHE_PROFILER_ENABLED=false by default).
--   - Stores ONLY four irreversible 8-byte truncated SHA-256 hashes (32 bytes
--     total per request) derived in gateway memory; zero prompt, code, tool
--     payload, or model response text is ever persisted.
-- ============================================================================

ALTER TABLE usage_event
    ADD COLUMN tools_hash  bytea,
    ADD COLUMN system_hash bytea,
    ADD COLUMN prefix_hash bytea,
    ADD COLUMN params_hash bytea;

ALTER TABLE usage_event
    ADD CONSTRAINT chk_usage_event_tools_hash_len
        CHECK (tools_hash IS NULL OR octet_length(tools_hash) = 8),
    ADD CONSTRAINT chk_usage_event_system_hash_len
        CHECK (system_hash IS NULL OR octet_length(system_hash) = 8),
    ADD CONSTRAINT chk_usage_event_prefix_hash_len
        CHECK (prefix_hash IS NULL OR octet_length(prefix_hash) = 8),
    ADD CONSTRAINT chk_usage_event_params_hash_len
        CHECK (params_hash IS NULL OR octet_length(params_hash) = 8);

CREATE INDEX idx_usage_event_cache_bust_session
    ON usage_event (tenant_id, session_id, occurred_at, id)
    WHERE session_id IS NOT NULL AND params_hash IS NOT NULL;

COMMENT ON COLUMN usage_event.tools_hash IS
    'Irreversible 8-byte truncated SHA-256 of canonical tools/tool_choice section (ADR-0031 D3; NULL when profiler disabled).';
COMMENT ON COLUMN usage_event.system_hash IS
    'Irreversible 8-byte truncated SHA-256 of canonical system/instructions section (ADR-0031 D3; NULL when profiler disabled).';
COMMENT ON COLUMN usage_event.prefix_hash IS
    'Irreversible 8-byte truncated SHA-256 of canonical history prefix excluding final turn (ADR-0031 D3; NULL when profiler disabled).';
COMMENT ON COLUMN usage_event.params_hash IS
    'Irreversible 8-byte truncated SHA-256 of canonical model/sampling parameters (ADR-0031 D3; NULL when profiler disabled).';
