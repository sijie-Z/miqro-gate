-- ============================================================================
-- V78 (#1426): 落库 X-Miqro-Claim-Status——客户端裁定结论(RESOLVED |
-- AMBIGUOUS | UNATTRIBUTED),网关 RequestContextResolver 早已解析并校验该头
-- (allowlist),ResolvedContext.claimStatus 也早已携带,但全链路到此为止:
-- 无落库列、无消费方,对客户端是"接受却静默丢弃"。
--
-- 后果是命中未归属策略的请求(POLICY_ROUTED)在 usage_event.resolution_status
-- 里一律记 POLICY_ROUTED——"证据打架"(AMBIGUOUS)与"完全无线索"
-- (UNATTRIBUTED)在用量与审计里不可分;外部评审对方案 §2.9 Q4 的裁决要求
-- 两者可分别计数。claim_source 不承担该判定语义(它是"最强证据来源",
-- 不是"客户端裁定结论"),替代不了。
--
-- 可空、纯增量,与 V54 六列同一批语义:未发送该头的请求保持 NULL;
-- 既有写入路径不受影响。
-- ============================================================================

ALTER TABLE usage_event
    ADD COLUMN claim_status varchar(16);

COMMENT ON COLUMN usage_event.claim_status IS
    '客户端裁定结论(声明,非事实):RESOLVED | AMBIGUOUS | UNATTRIBUTED(#1426,与 claim_source/confidence 同族声明头);NULL = 未发送该头或行早于 V78。AMBIGUOUS 与 UNATTRIBUTED 供外评 Q4 分别计数。';
