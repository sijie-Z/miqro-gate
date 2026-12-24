-- ============================================================================
-- V92: Cross-provider prompt cache orchestration policies (ADR-0031 D4).
--
-- Extends virtual_keys.cache_injection_policy beyond V87's ('OFF', 'BREAKPOINTS')
-- while preserving the NOT NULL varchar(16) column shape and 'OFF' default:
--   - 'OFF'              (default) transparent byte-identical passthrough;
--   - 'BREAKPOINTS'      (ADR-0023) Anthropic /v1/messages 5m ephemeral
--                        breakpoints on array tools/system/messages;
--   - 'BREAKPOINTS_1H'   (ADR-0031 D4-b) Anthropic /v1/messages 1h extended
--                        ephemeral TTL + byte-preserving string system block
--                        adaptation;
--   - 'OPENAI_CACHE_KEY' (ADR-0031 D4-a) OpenAI /v1/chat/completions &
--                        /v1/responses deterministic opaque prompt_cache_key
--                        injection when absent;
--   - 'FULL_1H'          (ADR-0031 D4) combines BREAKPOINTS_1H on /v1/messages
--                        and OPENAI_CACHE_KEY on OpenAI endpoints.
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
          AND pg_get_constraintdef(c.oid) LIKE '%cache_injection_policy%'
    LOOP
        EXECUTE format('ALTER TABLE virtual_keys DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END $$;

ALTER TABLE virtual_keys
    ADD CONSTRAINT chk_virtual_keys_cache_injection_policy
        CHECK (cache_injection_policy IN (
            'OFF', 'BREAKPOINTS', 'BREAKPOINTS_1H', 'OPENAI_CACHE_KEY', 'FULL_1H'
        ));
