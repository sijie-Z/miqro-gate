-- ============================================================================
-- V86: 会话维度用量聚合的支撑索引（对照 magpie 的 session cost 能力补的读路径）。
--
-- usage_event.session_id（V54）是客户端会话标识（X-Claude-Code-Session-Id），
-- 此前只作为观测元数据写库、从未被聚合。按会话分组时查询对
-- (tenant_id, occurred_at 窗口) 过滤后按 session_id 归组；单列 tenant_id 索引
-- 无法同时覆盖时间窗口与分组键，复合索引让这段扫描落在索引上。
--
-- session_id 可空（客户端未发送该头的行保持 NULL），B-tree 同样为 NULL 行建项，
-- 故 "无会话标识" 组与具名会话组一样能被索引支撑。
--
-- 只加索引，不改任何表结构；V1–V85 不动。
-- ============================================================================

CREATE INDEX idx_usage_event_session
    ON usage_event (tenant_id, session_id, occurred_at);
