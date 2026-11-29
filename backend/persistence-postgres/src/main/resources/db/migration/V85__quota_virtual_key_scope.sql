-- ============================================================================
-- 85. quota virtual-key scope (ADR-0029 D1).
--
-- Widen the scope enumerations of quota_rules and quota_enforcement from
-- ('USER', 'PROJECT') to ('USER', 'PROJECT', 'VIRTUAL_KEY'), so a rule can
-- target one virtual key: scope_id is virtual_keys.id (polymorphic, no FK —
-- same as the existing USER/PROJECT values).
--
-- This migration ONLY widens the enum values. The same-scope merge direction
-- changing from `min` to `max` (ADR-0029 D2) is a CODE change in
-- JdbcRouteSnapshotLoader, NOT a migration change: the per-rule rows, the
-- unique key uq_quota_rule and both indexes stay exactly as they are.
--
-- Constraint names were read back from a fully migrated schema
-- (pg_constraint) rather than guessed; they are the auto-generated names from
-- V23/V59.
-- ============================================================================
ALTER TABLE quota_rules DROP CONSTRAINT quota_rules_scope_type_check;
ALTER TABLE quota_rules ADD CONSTRAINT quota_rules_scope_type_check
    CHECK (scope_type IN ('USER', 'PROJECT', 'VIRTUAL_KEY'));

ALTER TABLE quota_enforcement DROP CONSTRAINT quota_enforcement_scope_type_check;
ALTER TABLE quota_enforcement ADD CONSTRAINT quota_enforcement_scope_type_check
    CHECK (scope_type IN ('USER', 'PROJECT', 'VIRTUAL_KEY'));
