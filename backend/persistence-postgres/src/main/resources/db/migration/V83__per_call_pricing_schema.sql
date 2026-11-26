-- ============================================================================
-- V83 (#1542 / ADR-0028 第 1 步): 按次计价的 schema 基座 + 按工具种类采集。
--
-- 本迁移只做两件事：
--   1. 让 price_snapshot 能诚实表达「这次的价格是每次多少元」，并把
--      token_type 改名为 price_dimension（一个能存 WEB_SEARCH_CALL 的列继续
--      叫 token_type 会误导每一个读表的人）。
--   2. 给 usage_event / request_usage_records 落「按种类」的服务端工具调用
--      次数与冻结价格列。
--
-- 边界（ADR-0028）：
--   * 存量语义零变化：price_unit 默认 PER_MILLION_TOKENS，四个 token 维度与
--     V5/V79 的行为完全一致。
--   * 按次维度（WEB_SEARCH_CALL / WEB_FETCH_CALL）本期只允许产品级通配行
--     （model_id = '*'）、平坦价（无档位）、且 source 只能是 MANUAL：
--       按次价是产品级人工决策；同步客户端只解析 token 报价，绝不能让
--       OFFICIAL 标签覆盖人工价（D7）。
--   * 计数列全部可空、无默认值：NULL = 上游没上报；0 = 上游明确报告 0。
--     价格列同样可空且绝不写 0——「没有价」与「免费」不是同一件事。
--   * 本迁移不写任何费率数字。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 0. 迁移前审计：V83 之前 model_id 只要求非空，'*' 可能被当作字面模型名录入。
--    把它静默重解释成通配会改变已有价格的含义——这里选择响亮失败，让操作者
--    先行清理/改名（ADR-0028 §4 第 1 步「迁移前审计」）。
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    wildcard_rows bigint;
BEGIN
    SELECT count(*) INTO wildcard_rows FROM price_snapshot WHERE model_id = '*';
    IF wildcard_rows > 0 THEN
        RAISE EXCEPTION
            'V83: % price_snapshot row(s) already use model_id = ''*'' as a literal model id. '
            'Review and rename them before applying V83; refusing to reinterpret existing data.',
            wildcard_rows;
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- 1. price_snapshot：显式单位 + 维度改名 + 约束
-- ---------------------------------------------------------------------------

-- V5 的行内 CHECK 由 PostgreSQL 自动命名为 price_snapshot_token_type_check
-- （已在 PostgreSQL 17.6 上用 information_schema/pg_constraint 实测确认）。
-- RENAME COLUMN 不会重命名约束本身，所以按该名字删除。
ALTER TABLE price_snapshot RENAME COLUMN token_type TO price_dimension;
ALTER TABLE price_snapshot DROP CONSTRAINT price_snapshot_token_type_check;

ALTER TABLE price_snapshot
    ADD COLUMN price_unit varchar(32) NOT NULL DEFAULT 'PER_MILLION_TOKENS';

ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_price_unit
    CHECK (price_unit IN ('PER_MILLION_TOKENS', 'PER_CALL'));

ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_dimension
    CHECK (price_dimension IN ('INPUT', 'OUTPUT', 'CACHE_READ', 'CACHE_CREATION',
                               'WEB_SEARCH_CALL', 'WEB_FETCH_CALL'));

-- 单位与维度必须匹配：token 四维只能按百万 token 计价，两个按次维度只能按次。
ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_unit_matches_dimension
    CHECK (
        (price_dimension IN ('INPUT', 'OUTPUT', 'CACHE_READ', 'CACHE_CREATION')
            AND price_unit = 'PER_MILLION_TOKENS')
        OR (price_dimension IN ('WEB_SEARCH_CALL', 'WEB_FETCH_CALL')
            AND price_unit = 'PER_CALL')
    );

-- 按次价必须是平坦价：V79 的档位以 token 累计量为选档依据，对「次数」没有定义。
ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_per_call_flat
    CHECK (price_unit <> 'PER_CALL'
           OR (tier_from_tokens IS NULL AND tier_to_tokens IS NULL));

-- 双向通配约束：本期只有产品级按次价（model_id = '*'），不存在模型级按次行，
-- 也不允许 token 维度使用通配。
ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_wildcard_implies_per_call
    CHECK (model_id <> '*' OR price_unit = 'PER_CALL');

ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_per_call_implies_wildcard
    CHECK (price_unit <> 'PER_CALL' OR model_id = '*');

-- 按次价只能由管理员手工录入（ADR-0028 D7）：同步/估算都没有按次报价事实。
ALTER TABLE price_snapshot
    ADD CONSTRAINT ck_price_snapshot_per_call_manual
    CHECK (price_unit <> 'PER_CALL' OR source = 'MANUAL');

COMMENT ON COLUMN price_snapshot.price_dimension IS
    'ADR-0028: 计价维度。INPUT/OUTPUT/CACHE_READ/CACHE_CREATION 为 token 维度（按每百万 token 计价）；WEB_SEARCH_CALL/WEB_FETCH_CALL 为按次维度（按每次计价）。V83 由 token_type 改名，存量四维语义不变。';
COMMENT ON COLUMN price_snapshot.price_unit IS
    'ADR-0028: 单位。PER_MILLION_TOKENS = unit_price 是每 1,000,000 token 的价格；PER_CALL = unit_price 是每次调用的价格。存量行默认 PER_MILLION_TOKENS。单位与 price_dimension 的匹配由 CHECK 钉死。';

-- V79 的 idx_price_snapshot_lookup 引用被重命名的列；PostgreSQL 在 RENAME
-- COLUMN 时会同步更新索引定义，无需重建（迁移测试断言索引仍可用）。

-- ---------------------------------------------------------------------------
-- 2. usage_event：按种类计数 + 两列按次冻结价
-- ---------------------------------------------------------------------------
ALTER TABLE usage_event ADD COLUMN web_search_calls bigint;
ALTER TABLE usage_event ADD COLUMN web_fetch_calls bigint;
ALTER TABLE usage_event ADD COLUMN price_web_search_call numeric(24,10);
ALTER TABLE usage_event ADD COLUMN price_web_fetch_call numeric(24,10);

COMMENT ON COLUMN usage_event.web_search_calls IS
    'ADR-0028: usage.server_tool_use.web_search_requests reported by the provider. NULL = not reported; 0 = explicitly reported zero. A missing per-kind counter is never written as 0.';
COMMENT ON COLUMN usage_event.web_fetch_calls IS
    'ADR-0028: usage.server_tool_use.web_fetch_requests reported by the provider. NULL = not reported; 0 = explicitly reported zero. A missing per-kind counter is never written as 0.';
COMMENT ON COLUMN usage_event.price_web_search_call IS
    'ADR-0028: frozen per-call price for web_search_calls (unit_price at PER_CALL). NULL = unpriced; never written as 0.';
COMMENT ON COLUMN usage_event.price_web_fetch_call IS
    'ADR-0028: frozen per-call price for web_fetch_calls (unit_price at PER_CALL). NULL = unpriced; never written as 0.';

-- ---------------------------------------------------------------------------
-- 3. request_usage_records：同样保留按种类计数（分区表 ADD COLUMN 自动传播）
-- ---------------------------------------------------------------------------
ALTER TABLE request_usage_records ADD COLUMN web_search_calls bigint;
ALTER TABLE request_usage_records ADD COLUMN web_fetch_calls bigint;

COMMENT ON COLUMN request_usage_records.web_search_calls IS
    'ADR-0028: usage.server_tool_use.web_search_requests reported by the provider. NULL = not reported; 0 = explicitly reported zero.';
COMMENT ON COLUMN request_usage_records.web_fetch_calls IS
    'ADR-0028: usage.server_tool_use.web_fetch_requests reported by the provider. NULL = not reported; 0 = explicitly reported zero.';
