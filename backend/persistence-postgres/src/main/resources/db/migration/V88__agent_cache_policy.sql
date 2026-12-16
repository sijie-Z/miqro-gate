-- ============================================================================
-- V88: Agent-native exact cache policy (ADR-0031 D1).
--
-- Extends virtual_keys.cache_policy beyond V4's ('DISABLED', 'ENABLED') to add
-- 'POLICY_EXACT_WITH_TOOLS':
--   - default remains 'DISABLED' (ADR-0009/ADR-0031 §0);
--   - keys set to 'POLICY_EXACT_WITH_TOOLS' opt into gateway response caching
--     without requiring X-MiQroKey-Cacheable: 1 (X-MiQroKey-Cacheable: 0 still
--     opts out), permit tool definitions in requests, require deterministic
--     sampling, bypass semanticScope in favor of full canonical body hashing,
--     and still refuse caching any response containing tool calls.
-- ============================================================================
DO $$
DECLARE
    constraint_name text;
BEGIN
    FOR constraint_name IN
        SELECT c.conname
        FROM pg_constraint c
        WHERE c.conrelid = 'virtual_keys'::regclass
          AND c.contype = 'c'
          AND pg_get_constraintdef(c.oid) LIKE '%cache_policy%'
    LOOP
        EXECUTE format('ALTER TABLE virtual_keys DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END $$;

ALTER TABLE virtual_keys
    ADD CONSTRAINT chk_virtual_keys_cache_policy
        CHECK (cache_policy IN ('DISABLED', 'ENABLED', 'POLICY_EXACT_WITH_TOOLS'));
