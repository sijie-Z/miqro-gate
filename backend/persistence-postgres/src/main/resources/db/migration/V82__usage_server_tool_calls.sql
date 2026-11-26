-- ============================================================================
-- V82: 服务端工具调用次数采集（只采集与持久化，不参与计价）。
--
-- Anthropic Messages 响应在 usage.server_tool_use 中报告服务端工具调用
-- （当前为 web_search_requests，未来可能增加 web_fetch_requests）。该事实
-- 此前被静默丢弃：网关只保留 token 计数，工具调用数从未落库。
--
-- 列语义：
--   * 可空，无默认值。NULL = 上游没有上报 server_tool_use；
--     0 = 上游明确报告了 0 次。两者是不同事实，缺失写成 0 会让「未知」
--     读成「没发生」——与 usage_missing / price 列同一纪律。
--   * 计数口径 = usage.server_tool_use 中所有数值字段之和，非数值字段忽略。
--   * 迁移只是保留事实；本列不参与任何计价或金额计算。
--
-- 两张表同步：
--   * usage_event —— 分级用量统计事实表（网关批量写）；
--   * request_usage_records —— 逐请求生命周期审计（分区表，ADD COLUMN
--     自动传播到现有分区）。
-- ============================================================================

ALTER TABLE usage_event ADD COLUMN server_tool_calls bigint;

COMMENT ON COLUMN usage_event.server_tool_calls IS
    'Server-side tool invocations reported by the provider (sum of usage.server_tool_use numeric counters). NULL = not reported; 0 = explicitly reported zero. Observation only — never priced by this column.';

ALTER TABLE request_usage_records ADD COLUMN server_tool_calls bigint;

COMMENT ON COLUMN request_usage_records.server_tool_calls IS
    'Server-side tool invocations reported by the provider (sum of usage.server_tool_use numeric counters). NULL = not reported; 0 = explicitly reported zero. Observation only — never priced by this column.';
