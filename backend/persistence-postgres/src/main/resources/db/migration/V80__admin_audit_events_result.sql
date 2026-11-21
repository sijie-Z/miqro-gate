-- ============================================================================
-- V80 (#1522-adjacent, owner decision 2026-11-22): 审计链记录「结果」。
--
-- 现状：admin_audit_events 只记录成功的写操作。一条只含成功的链，读不出
-- 「没人尝试过」与「有人尝试但被拒绝」的区别——而对凭证治理来说，失败的
-- 轮换 / 吊销 / 改配额尝试恰恰是最该留痕的内部人信号（权限边界被撞、
-- 脚本跑错、内部人试探）。
--
-- 本迁移只加一个可空列 result：
--   * NULL  = 迁移之前的历史行（当时不记录结果，不能反推成功）
--   * 'SUCCESS' / 'FAILURE' = 新写入的行
--
-- ⚠️ result **不参与** 审计链哈希。链保护的是「谁在什么时候做了什么」，
-- 哈希输入是 (previousHash, id, tenantId, actorId, action, targetType,
-- targetId, changeSummary, adminRequestId, createdAt)。把 result 加进去会
-- 让**所有既有行**的链校验失效（见 V3 的链定义与 AuditChainIntegrityTest）。
-- 因此 result 是链外事实：它可以被改写而不破坏链，这一点必须写进文档，
-- 而不是让读者以为链保护了它。
-- ============================================================================

ALTER TABLE admin_audit_events
    ADD COLUMN result varchar(16);

ALTER TABLE admin_audit_events
    ADD CONSTRAINT admin_audit_events_result_check
    CHECK (result IS NULL OR result IN ('SUCCESS', 'FAILURE'));

COMMENT ON COLUMN admin_audit_events.result IS
    'Outcome of the attempted action (#1522-adjacent). NULL for rows written before this column existed — their outcome is unknown, not successful. Deliberately NOT part of the hash chain: the chain covers who/what/when, not whether the attempt succeeded.';
