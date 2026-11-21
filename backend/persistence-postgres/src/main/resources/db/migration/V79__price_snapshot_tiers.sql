-- ============================================================================
-- V79 (#1299 / 竞品缺口 §3.1): 价格快照支持阶梯档位。
--
-- 现状：price_snapshot 只有单一 unit_price，取价一律「最接近 effective_from 的
-- 一行」。database-schema.md:241 自己写明「单价 × 数量 只在费率平坦时成立，
-- 引入阶梯价/免费额度后不成立」，:268 又预留了 amount_delta 列「避免以后为
-- 阶梯价再改一次表」——但阶梯档位本身从未落库，于是遇到分段计价的供应商时，
-- 成本会静默算错（给出一个错误数字，而不是报错）。
--
-- 本迁移只加「档位区间」，不改存量语义：
--   * tier_from_tokens / tier_to_tokens 均可空；
--   * 两列都为 NULL 表示**平坦价**——这正是所有存量行的形态，行为零变化；
--   * tier_from_tokens 含、tier_to_tokens 不含（左闭右开，与全仓的窗口语义一致，
--     见 V8 的 [from, to) 约定）；
--   * tier_to_tokens 为 NULL 表示「该档无上界」。
--
-- 取价口径（由 UsagePriceBackfillService 实现，不在 DB 层）：
--   按「该事件所属计费窗口内、同一 (product, model, token_type) 的累计 token 量」
--   落在哪个档位来选行；无档位定义时回退到既有的「最近 effective_from」。
--   ⚠️ 累计量是**网关侧可观测的** token 数，不是供应商账单口径——供应商可能按
--   日历月累计、可能按合同周期累计，两者不保证一致。因此阶梯价下的成本应视为
--   **估算**，用量 API 的 pricingStatus 会据此标注（见 #766 的既有口径）。
--
-- 约束：
--   * 同一 (product, model, token_type, effective_from) 下档位不得重叠；
--   * tier_from_tokens >= 0；
--   * tier_to_tokens > tier_from_tokens（若给出）。
-- 这些用 CHECK 表达，重叠检测留给写入路径（区间重叠的 EXCLUDE 需要 btree_gist
-- 扩展，本仓库尚未启用，且写入量极小，服务层校验足够）。
-- ============================================================================

ALTER TABLE price_snapshot
    ADD COLUMN tier_from_tokens bigint,
    ADD COLUMN tier_to_tokens   bigint;

ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_tier_range
    CHECK (
        (tier_from_tokens IS NULL AND tier_to_tokens IS NULL)
        OR (tier_from_tokens IS NOT NULL AND tier_from_tokens >= 0
            AND (tier_to_tokens IS NULL OR tier_to_tokens > tier_from_tokens))
    );

COMMENT ON COLUMN price_snapshot.tier_from_tokens IS
    '#1299 阶梯档位下界（含）。NULL 且 tier_to_tokens 也为 NULL = 平坦价（存量形态）。';
COMMENT ON COLUMN price_snapshot.tier_to_tokens IS
    '#1299 阶梯档位上界（不含）。NULL = 该档无上界。左闭右开与 V8 的 [from, to) 一致。';

-- 取价查询会带上档位条件，索引补上两列避免回表。
DROP INDEX IF EXISTS idx_price_snapshot_lookup;

CREATE INDEX idx_price_snapshot_lookup
    ON price_snapshot (provider_product_id, model_id, token_type, effective_from DESC,
                       tier_from_tokens);
