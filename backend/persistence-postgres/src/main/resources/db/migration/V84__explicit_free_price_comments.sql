-- ============================================================================
-- V84 (ADR-0028 修订 2026-11-27): 显式免费（unit_price = 0）的列注释。
--
-- 本迁移**只改列注释**：不改数据、不改任何 CHECK、不改索引或列类型。
-- 现有约束本来就不要求 unit_price > 0；本次修订只是把
-- 「0 = 管理员确认这一项不收费」与「NULL / 无价目行 = 没有价格事实」
-- 写进 schema 文档，避免读表的人把 0 误读成「未定价」或反过来。
--
-- 状态判定上的区别（ADR-0028 修订）：
--   * 0   → 该维度已定价，成本贡献 0，行可以为 COMPLETE，base_cost_amount 可为 0；
--   * NULL → 该维度未定价（没有生效价目行），行至少 PARTIAL，金额保持 NULL。
-- ============================================================================

COMMENT ON COLUMN usage_event.price_web_search_call IS
    'ADR-0028 (V84 revision): frozen per-call price for web_search_calls (unit_price at PER_CALL). NULL = no price fact; 0 = explicitly free (admin-confirmed). 0 and NULL are distinct: 0 is priced and contributes 0 to cost (row may be COMPLETE); NULL is unpriced (row at least PARTIAL).';

COMMENT ON COLUMN usage_event.price_web_fetch_call IS
    'ADR-0028 (V84 revision): frozen per-call price for web_fetch_calls (unit_price at PER_CALL). NULL = no price fact; 0 = explicitly free (admin-confirmed). 0 and NULL are distinct: 0 is priced and contributes 0 to cost (row may be COMPLETE); NULL is unpriced (row at least PARTIAL).';

COMMENT ON COLUMN price_snapshot.unit_price IS
    'ADR-0028 (V84 revision): unit price in the unit given by price_unit. 0 is legal and means explicitly free (admin-confirmed), not "unknown"; unknown is represented by the absence of a price row, never by 0. Negative values remain invalid (rejected by the admin API).';
