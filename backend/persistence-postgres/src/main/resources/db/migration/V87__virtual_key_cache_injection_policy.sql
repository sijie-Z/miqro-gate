-- ============================================================================
-- V87: per-key request-side cache breakpoint injection (ADR-0023).
--
-- This is the explicit, opt-in exception to the transparent-proxy red line:
-- a key whose policy is BREAKPOINTS lets the gateway add (never remove or
-- reorder) Anthropic `cache_control` breakpoints on POST /v1/messages, capped
-- at 4 total. The default OFF keeps the forwarded bytes byte-identical.
--
-- The policy is a per-key switch only (ADR-0023 §0/§4.4); there is no
-- service-level default and no project-level override in this round.
-- ============================================================================
ALTER TABLE virtual_keys
    ADD COLUMN cache_injection_policy varchar(16) NOT NULL DEFAULT 'OFF'
        CHECK (cache_injection_policy IN ('OFF', 'BREAKPOINTS'));
