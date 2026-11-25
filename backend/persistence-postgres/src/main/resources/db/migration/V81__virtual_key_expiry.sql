-- ============================================================================
-- V81 (#1476-adjacent, owner decision 2026-11-25): Virtual Key 可选到期时间。
--
-- 现状：virtual_keys 永不过期。凭证治理卖「可追踪 / 可轮换 / 可吊销」，缺
-- 「会自己过期」这一环——一把泄露的 key 唯一的处置是「发现 → 吊销」，没有
-- 自动兜底。
--
-- 与既有先例 1:1 同构（api_consumers.expires_at，V39 / #322）：
--   * 可空列，NULL = 永不过期；存量行全部 NULL，行为零变化；
--   * 只存**绝对时间**，不存相对时长——快照没有「创建时刻」可作基准，
--     相对时长在重试与时区下会漂移（LiteLLM 用 duration 入参、服务端换算，
--     我们只在 API 层接受快捷时长、落库一律绝对时间）；
--   * 判定 `now >= expires_at` 即失效（到点即拒）。边界必须测：
--     恰好等于也必须拒绝。
--
-- 状态刻意**不**加 EXPIRED 枚举值：status 是库列且被快照 loader 用作过滤条件，
-- 引入 EXPIRED 就得有定时任务写库，制造「快照与库不一致」的窗口。过期是
-- **派生显示态**（由 expires_at 与当前时间算出来），不是持久状态。
-- 这与 LiteLLM（派生 4 态）一致，与 New API（写回库的 4 态枚举）相反。
--
-- 到期提醒复用 V36/V39 的事件型告警模式（默认无规则 = 关闭，opt-in）：
-- 新增 alert_rules 类型 VIRTUAL_KEY_EXPIRING。
--
-- 为什么不加「到期宽限期」：轮换已有 ROTATING + revoked_at 的宽限期（那才是
-- 给客户端切换时间的位置）。给 expires_at 加宽限会让「法定失效时间」不可预测，
-- 审计与对账都会出问题。
-- ============================================================================

ALTER TABLE virtual_keys ADD COLUMN expires_at timestamptz;

COMMENT ON COLUMN virtual_keys.expires_at IS
    'Optional hard expiry (#1476-adjacent). NULL = never expires. Authentication fails at or after this instant. Absolute time only — the gateway snapshot has no creation time to anchor a relative duration.';

ALTER TABLE alert_rules DROP CONSTRAINT alert_rules_type_check;
ALTER TABLE alert_rules
    ADD CONSTRAINT alert_rules_type_check
    CHECK (type IN ('USAGE_MISSING_RATE', 'UPSTREAM_ERROR_RATE', 'BALANCE_UNAVAILABLE', 'USAGE_SURGE',
                    'BUDGET_THRESHOLD', 'QUOTA_THRESHOLD',
                    'MODEL_APPROVAL_SUBMITTED', 'MODEL_APPROVAL_APPROVED', 'MODEL_APPROVAL_REJECTED',
                    'ADMIN_API_KEY_EXPIRING', 'CONSUMER_KEY_EXPIRING',
                    'USAGE_QUEUE_SATURATION',
                    'UPSTREAM_RATE_LIMITED', 'KEY_REQUEST_RATE',
                    'VIRTUAL_KEY_EXPIRING'));
