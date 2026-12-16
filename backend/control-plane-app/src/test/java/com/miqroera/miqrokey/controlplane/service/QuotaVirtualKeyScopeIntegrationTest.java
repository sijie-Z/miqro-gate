package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.QuotaRuleView;
import com.miqroera.miqrokey.controlplane.dto.UpsertQuotaRuleRequest;
import com.miqroera.miqrokey.domain.model.QuotaAction;
import com.miqroera.miqrokey.domain.model.QuotaMetric;
import com.miqroera.miqrokey.domain.model.QuotaPeriod;
import com.miqroera.miqrokey.domain.model.QuotaRuleStatus;
import com.miqroera.miqrokey.domain.model.QuotaScopeType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * VIRTUAL_KEY-scope quota rules (ADR-0029): the watermark is the key's own
 * usage, and the evaluator only produces verdicts for keys the gateway can
 * actually route.
 *
 * <p>
 * The evaluation test is deliberately shaped as "key usage 100, tenant usage
 * 10000, limit 500": the old implementation mapped a non-USER scope id to null
 * and would have judged the whole tenant, so a degenerate dispatch fails here
 * without any compile error. The second phase raises the key's own usage above
 * the limit and expects the verdict, which also proves the rule was not
 * silently skipped as unroutable.
 * </p>
 *
 * <p>
 * The routability cases mirror the gateway's real predicate exactly (loader
 * ACTIVE/grace filter + request-time expiry): an unexpired ROTATING key inside
 * its grace window still produces a verdict; ROTATING-inside-grace-but-expired,
 * expired ACTIVE, REVOKED, DISABLED and a disabled owner do not, and any
 * previously recorded row is cleared.
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
@DisplayName("VIRTUAL_KEY quota scope evaluation and routability (PostgreSQL)")
class QuotaVirtualKeyScopeIntegrationTest {

    private static final UUID TENANT = UUID.fromString("1e000000-0000-4000-8000-00000000c085");
    private static final UUID ADMIN = UUID.fromString("1e000000-0000-4000-8000-00000000a085");
    private static final UUID OWNER = UUID.fromString("1e000000-0000-4000-8000-00000000b085");
    private static final UUID PROVIDER = UUID.fromString("1e000000-0000-4000-8000-000000000085");
    private static final UUID PRODUCT = UUID.fromString("1e000000-0000-4000-8000-000000000086");
    private static final UUID SUBSCRIPTION = UUID.fromString("1e000000-0000-4000-8000-000000000087");
    private static final UUID CREDENTIAL = UUID.fromString("1e000000-0000-4000-8000-000000000088");
    private static final UUID PROJECT = UUID.fromString("1e000000-0000-4000-8000-000000000089");
    private static final UUID GRANT = UUID.fromString("1e000000-0000-4000-8000-00000000008a");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
    }

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    QuotaEnforcementService quotaEnforcement;
    @Autowired
    AdminQuotaRuleService adminQuotaRules;
    @MockitoSpyBean
    RouteRefreshPublisher routeRefreshPublisher;

    @BeforeEach
    void setUp() {
        reset();
        seedBase();
    }

    @AfterEach
    void tearDown() {
        reset();
    }

    // ------------------------------------------------------------------
    // Evaluation口径 (ADR-0029 D6)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Key 规则按该 Key 的用量判定：Key 100 / 租户 10000 / 阈值 500 → 不超限；Key 自身涨到 550 → 超限")
    void keyWatermarkUsesKeyUsageNotTenantUsage() {
        UUID rule = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        insertKey(key, "ACTIVE", null, null, OWNER);
        insertRejectRule(rule, key, 500L);
        // 100 tokens on the governed key, 9900 on another key of the same tenant.
        insertUsage(key, 100L);
        insertUsage(UUID.randomUUID(), 9_900L);

        quotaEnforcement.evaluate();

        assertThat(blockedRows(rule)).as("Key 用量 100 < 阈值 500，租户总量 10000 不得参与判定").isZero();

        // The rule must still be live: raising the key's own usage above the limit
        // produces the verdict. This also proves the evaluator did not skip the rule
        // as unroutable.
        insertUsage(key, 450L);
        quotaEnforcement.evaluate();

        assertThat(blockedRows(rule)).as("Key 用量 550 >= 阈值 500 → 必须产生判定").isEqualTo(1);
        assertThat(blockedScope(rule)).isEqualTo(QuotaScopeType.VIRTUAL_KEY.name() + "|" + key);
    }

    // ------------------------------------------------------------------
    // Routability, one case at a time (ADR-0029 D7)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("宽限期内、未过期的 ROTATING Key 仍可路由 → 产生执行行")
    void rotatingKeyInsideGraceStillProducesVerdict() {
        UUID rule = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        insertKey(key, "ROTATING", Instant.now().plusSeconds(3_600), null, OWNER);
        insertRejectRule(rule, key, 500L);
        insertUsage(key, 1_000L);

        quotaEnforcement.evaluate();

        assertThat(blockedRows(rule)).as("宽限期内的 ROTATING Key 还能发请求，规则必须继续生效").isEqualTo(1);
    }

    @Test
    @DisplayName("宽限期已过的 ROTATING Key（revoked_at <= now）→ 不产生执行行")
    void rotatingKeyOutsideGraceProducesNoVerdict() {
        UUID rule = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        insertKey(key, "ROTATING", Instant.now().minusSeconds(60), null, OWNER);
        insertRejectRule(rule, key, 500L);
        insertUsage(key, 1_000L);

        quotaEnforcement.evaluate();

        assertThat(blockedRows(rule)).as("加载器只取宽限期内的 ROTATING（revoked_at > now），宽限期外不可路由").isZero();
    }

    @Test
    @DisplayName("宽限期内但已过期的 ROTATING Key → 不产生执行行，且旧执行行被清除并发布刷新")
    void rotatingKeyExpiredInsideGraceProducesNoVerdictAndClearsRecordedRow() {
        UUID rule = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        insertKey(key, "ROTATING", Instant.now().plusSeconds(3_600), Instant.now().minusSeconds(60), OWNER);
        insertRejectRule(rule, key, 500L);
        insertUsage(key, 1_000L);
        seedRecordedBlock(rule, key);

        quotaEnforcement.evaluate();

        assertThat(blockedRows(rule)).as("KeyRecord 对每把已加载 Key 都检查过期：宽限期内已过期也不可路由").isZero();
        assertThat(ruleStillExists(rule)).as("跳过评估不等于删除规则：规则本身仍可查询（审计事实）").isTrue();
        verify(routeRefreshPublisher, atLeastOnce()).publishChanged();
    }

    @Test
    @DisplayName("已过期的 ACTIVE Key → 不产生执行行")
    void expiredActiveKeyProducesNoVerdict() {
        UUID rule = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        insertKey(key, "ACTIVE", null, Instant.now().minusSeconds(60), OWNER);
        insertRejectRule(rule, key, 500L);
        insertUsage(key, 1_000L);

        quotaEnforcement.evaluate();

        assertThat(blockedRows(rule)).as("ACTIVE 但已过期 → VirtualKeyResolver 拒绝请求，规则不得继续拦").isZero();
    }

    @Test
    @DisplayName("REVOKED / DISABLED Key → 不产生执行行")
    void revokedOrDisabledKeysProduceNoVerdict() {
        UUID revokedRule = UUID.randomUUID();
        UUID revokedKey = UUID.randomUUID();
        UUID disabledRule = UUID.randomUUID();
        UUID disabledKey = UUID.randomUUID();
        insertKey(revokedKey, "REVOKED", null, null, OWNER);
        insertKey(disabledKey, "DISABLED", null, null, OWNER);
        insertRejectRule(revokedRule, revokedKey, 500L);
        insertRejectRule(disabledRule, disabledKey, 500L);
        insertUsage(revokedKey, 1_000L);
        insertUsage(disabledKey, 1_000L);

        quotaEnforcement.evaluate();

        assertThat(blockedRows(revokedRule)).as("REVOKED Key 不参与路由").isZero();
        assertThat(blockedRows(disabledRule)).as("DISABLED Key 不参与路由").isZero();
    }

    @Test
    @DisplayName("属主已停用 → Key 不可路由，不产生执行行")
    void disabledOwnerMakesKeyUnroutable() {
        UUID rule = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        insertKey(key, "ACTIVE", null, null, OWNER);
        insertRejectRule(rule, key, 500L);
        insertUsage(key, 1_000L);
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE id = :id", new MapSqlParameterSource("id", OWNER));

        quotaEnforcement.evaluate();

        assertThat(blockedRows(rule)).as("加载器 JOIN users WHERE status='ACTIVE'：属主停用即不可路由").isZero();
    }

    // ------------------------------------------------------------------
    // Admin scope validation / view naming (ADR-0029 §4 step 2)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("管理端接受 VIRTUAL_KEY 作用域，视图返回 Key 名称与 display prefix")
    void adminScopeAcceptsVirtualKeyAndRendersItsName() {
        UUID key = UUID.randomUUID();
        insertKey(key, "ACTIVE", null, null, OWNER, "claude-code-main", "mk_live_pre");

        QuotaRuleView view = adminQuotaRules
                .put(TENANT, ADMIN,
                        new UpsertQuotaRuleRequest(QuotaScopeType.VIRTUAL_KEY, key, QuotaMetric.TOKENS,
                                QuotaPeriod.DAILY, 500L, 80, QuotaRuleStatus.ACTIVE, QuotaAction.REJECT),
                        "adr0029-scope-ok");

        assertThat(view.scopeType()).isEqualTo(QuotaScopeType.VIRTUAL_KEY);
        assertThat(view.scopeId()).isEqualTo(key);
        assertThat(view.scopeName()).isEqualTo("claude-code-main");
        assertThat(view.scopeTag()).isEqualTo("mk_live_pre");
    }

    @Test
    @DisplayName("Key 没有 name 时 scopeName 回退到 display prefix")
    void adminScopeFallsBackToDisplayPrefixWithoutAName() {
        UUID key = UUID.randomUUID();
        insertKey(key, "ACTIVE", null, null, OWNER, null, "mk_noname_pre");

        QuotaRuleView view = adminQuotaRules.put(
                TENANT, ADMIN, new UpsertQuotaRuleRequest(QuotaScopeType.VIRTUAL_KEY, key, QuotaMetric.TOKENS,
                        QuotaPeriod.DAILY, 500L, 80, QuotaRuleStatus.ACTIVE, QuotaAction.REJECT),
                "adr0029-scope-noname");

        assertThat(view.scopeName()).isEqualTo("mk_noname_pre");
        assertThat(view.scopeTag()).isEqualTo("mk_noname_pre");
    }

    @Test
    @DisplayName("不存在的 Key 作用域 → 404 SCOPE_NOT_FOUND")
    void unknownKeyScopeIsRejected() {
        assertThatThrownBy(() -> adminQuotaRules.put(TENANT, ADMIN,
                new UpsertQuotaRuleRequest(QuotaScopeType.VIRTUAL_KEY, UUID.randomUUID(), QuotaMetric.TOKENS,
                        QuotaPeriod.DAILY, 500L, 80, QuotaRuleStatus.ACTIVE, QuotaAction.REJECT),
                "adr0029-scope-missing")).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("SCOPE_NOT_FOUND"));
    }

    @Test
    @DisplayName("ADR-0029 D7：scopeInactive 与可路由性谓词逐态一致（含 list / listForUser / USER / PROJECT）")
    void scopeInactiveMatchesRoutabilityPredicateAcrossAllStates() {
        UUID activeKey = UUID.randomUUID();
        UUID rotatingInGraceKey = UUID.randomUUID();
        UUID rotatingExpiredKey = UUID.randomUUID();
        UUID rotatingPastGraceKey = UUID.randomUUID();
        UUID expiredActiveKey = UUID.randomUUID();
        UUID disabledKey = UUID.randomUUID();
        UUID revokedKey = UUID.randomUUID();
        UUID disabledOwner = UUID.randomUUID();
        UUID disabledOwnerKey = UUID.randomUUID();

        insertUser(disabledOwner, "adr0029-disabled-owner", "USER", "DISABLED");
        insertKey(activeKey, "ACTIVE", null, Instant.now().plusSeconds(3600), OWNER, "k-active", "mk_act");
        insertKey(rotatingInGraceKey, "ROTATING", Instant.now().plusSeconds(3600), Instant.now().plusSeconds(7200),
                OWNER, "k-rot-ok", "mk_rotok");
        insertKey(rotatingExpiredKey, "ROTATING", Instant.now().plusSeconds(3600), Instant.now().minusSeconds(60),
                OWNER, "k-rot-exp", "mk_rotexp");
        insertKey(rotatingPastGraceKey, "ROTATING", Instant.now().minusSeconds(60), null, OWNER, "k-rot-past",
                "mk_rotpast");
        insertKey(expiredActiveKey, "ACTIVE", null, Instant.now().minusSeconds(60), OWNER, "k-exp", "mk_exp");
        insertKey(disabledKey, "DISABLED", null, null, OWNER, "k-dis", "mk_dis");
        insertKey(revokedKey, "REVOKED", null, null, OWNER, "k-rev", "mk_rev");
        insertKey(disabledOwnerKey, "ACTIVE", null, null, disabledOwner, "k-own-dis", "mk_owndis");

        UUID userRule = UUID.randomUUID();
        UUID projectRule = UUID.randomUUID();
        jdbc.update(
                """
                        INSERT INTO quota_rules (id, tenant_id, scope_type, scope_id, metric, period, action,
                            limit_value, warn_percent, status, created_by, version, created_at, updated_at)
                        VALUES (:id, :tenant, 'USER', :scopeId, 'TOKENS', 'DAILY', 'REJECT', 500, 80, 'ACTIVE', :admin, 0, now(), now())
                        """,
                new MapSqlParameterSource("id", userRule).addValue("tenant", TENANT).addValue("scopeId", OWNER)
                        .addValue("admin", ADMIN));
        jdbc.update(
                """
                        INSERT INTO quota_rules (id, tenant_id, scope_type, scope_id, metric, period, action,
                            limit_value, warn_percent, status, created_by, version, created_at, updated_at)
                        VALUES (:id, :tenant, 'PROJECT', :scopeId, 'TOKENS', 'DAILY', 'REJECT', 500, 80, 'ACTIVE', :admin, 0, now(), now())
                        """,
                new MapSqlParameterSource("id", projectRule).addValue("tenant", TENANT).addValue("scopeId", PROJECT)
                        .addValue("admin", ADMIN));

        UUID rActive = UUID.randomUUID();
        UUID rRotOk = UUID.randomUUID();
        UUID rRotExp = UUID.randomUUID();
        UUID rRotPast = UUID.randomUUID();
        UUID rExp = UUID.randomUUID();
        UUID rDis = UUID.randomUUID();
        UUID rRev = UUID.randomUUID();
        UUID rOwnDis = UUID.randomUUID();
        insertRejectRule(rActive, activeKey, 500L);
        insertRejectRule(rRotOk, rotatingInGraceKey, 500L);
        insertRejectRule(rRotExp, rotatingExpiredKey, 500L);
        insertRejectRule(rRotPast, rotatingPastGraceKey, 500L);
        insertRejectRule(rExp, expiredActiveKey, 500L);
        insertRejectRule(rDis, disabledKey, 500L);
        insertRejectRule(rRev, revokedKey, 500L);
        insertRejectRule(rOwnDis, disabledOwnerKey, 500L);

        var byId = adminQuotaRules.list(TENANT).stream()
                .collect(java.util.stream.Collectors.toMap(QuotaRuleView::id, v -> v));

        assertThat(byId.get(userRule).scopeInactive()).as("USER 规则恒为 false").isFalse();
        assertThat(byId.get(projectRule).scopeInactive()).as("PROJECT 规则恒为 false").isFalse();
        assertThat(byId.get(rActive).scopeInactive()).as("ACTIVE 且未过期 → 可路由").isFalse();
        assertThat(byId.get(rRotOk).scopeInactive()).as("ROTATING 宽限期内且未过期 → 可路由").isFalse();
        assertThat(byId.get(rRotExp).scopeInactive()).as("ROTATING 宽限期内但已过期 → 作用域已失效").isTrue();
        assertThat(byId.get(rRotPast).scopeInactive()).as("ROTATING 宽限期已过 → 作用域已失效").isTrue();
        assertThat(byId.get(rExp).scopeInactive()).as("ACTIVE 但已过期 → 作用域已失效").isTrue();
        assertThat(byId.get(rDis).scopeInactive()).as("DISABLED → 作用域已失效").isTrue();
        assertThat(byId.get(rRev).scopeInactive()).as("REVOKED → 作用域已失效").isTrue();
        assertThat(byId.get(rOwnDis).scopeInactive()).as("属主 DISABLED → 作用域已失效").isTrue();

        // Single-rule view and self-service listForUser agree with list().
        assertThat(adminQuotaRules.view(TENANT, rRev).scopeInactive()).isTrue();
        assertThat(adminQuotaRules.view(TENANT, rActive).scopeInactive()).isFalse();
        var selfById = adminQuotaRules.listForUser(TENANT, OWNER).stream()
                .collect(java.util.stream.Collectors.toMap(QuotaRuleView::id, v -> v));
        assertThat(selfById.get(rActive).scopeInactive()).isFalse();
        assertThat(selfById.get(rRev).scopeInactive()).isTrue();
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private void seedBase() {
        jdbc.update("""
                INSERT INTO tenants (id, code, name, status, version, created_at, updated_at)
                VALUES (:id, 'adr0029-vk', 'ADR-0029 VK', 'ACTIVE', 0, now(), now())
                """, new MapSqlParameterSource("id", TENANT));
        insertUser(ADMIN, "adr0029-admin", "SYSTEM_ADMIN", "ACTIVE");
        insertUser(OWNER, "adr0029-owner", "USER", "ACTIVE");
        jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version)
                VALUES (:id, 'adr0029-provider', 'ADR-0029 Provider', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", PROVIDER));
        jdbc.update("""
                INSERT INTO provider_products
                    (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                     supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                VALUES (:product, :provider, 'adr0029-product', 'ADR-0029 Product', 'PAYG', 'SINGLE_SHARED',
                        '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
                """, new MapSqlParameterSource("product", PRODUCT).addValue("provider", PROVIDER));
        jdbc.update("""
                INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                VALUES (:id, :tenant, 'ADR29-P1', 'ADR-0029 Project', 'ACTIVE', 'adr0029', 0)
                """, new MapSqlParameterSource("id", PROJECT).addValue("tenant", TENANT));
        jdbc.update("""
                INSERT INTO upstream_subscriptions
                    (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                VALUES (:id, :tenant, :product, 'ADR-0029 Sub', 'PAYG', 'ACTIVE', 0)
                """,
                new MapSqlParameterSource("id", SUBSCRIPTION).addValue("tenant", TENANT).addValue("product", PRODUCT));
        jdbc.update("""
                INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                VALUES (:id, :tenant, :subscription, 'ADR-0029 Cred', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", CREDENTIAL).addValue("tenant", TENANT).addValue("subscription",
                SUBSCRIPTION));
        jdbc.update(
                """
                        INSERT INTO project_provider_grants
                            (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by, version)
                        VALUES (:id, :tenant, :project, :product, :credential, 'ACTIVE', :admin, 0)
                        """,
                new MapSqlParameterSource("id", GRANT).addValue("tenant", TENANT).addValue("project", PROJECT)
                        .addValue("product", PRODUCT).addValue("credential", CREDENTIAL).addValue("admin", ADMIN));
    }

    private void insertUser(UUID id, String username, String role, String status) {
        jdbc.update("""
                INSERT INTO users (id, tenant_id, username, display_name, password_hash, role, status,
                    must_change_password, failed_login_count, version, created_at, updated_at)
                VALUES (:id, :tenant, :username, :username, 'x', :role, :status, false, 0, 0, now(), now())
                """, new MapSqlParameterSource("id", id).addValue("tenant", TENANT).addValue("username", username)
                .addValue("role", role).addValue("status", status));
    }

    private void insertKey(UUID keyId, String status, Instant revokedAt, Instant expiresAt, UUID owner) {
        insertKey(keyId, status, revokedAt, expiresAt, owner, "adr0029-key-" + keyId, "mk_adr29_pre");
    }

    private void insertKey(UUID keyId, String status, Instant revokedAt, Instant expiresAt, UUID owner, String name,
            String displayPrefix) {
        jdbc.update("""
                INSERT INTO virtual_keys
                    (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id, project_id,
                     grant_id, upstream_credential_id, purpose, name, cache_policy, status, created_at, last_used_at,
                     revoked_at, expires_at, version)
                VALUES (:id, :tenant, :publicId, decode('c0ffee', 'hex'), :prefix, 'Zq9X', :owner, :project, :grant,
                        :credential, 'CLAUDE_CODE', :name, 'DISABLED', :status, now(), null, :revokedAt, :expiresAt, 0)
                """,
                new MapSqlParameterSource("id", keyId).addValue("tenant", TENANT).addValue("publicId", "pk-" + keyId)
                        .addValue("prefix", displayPrefix).addValue("owner", owner).addValue("project", PROJECT)
                        .addValue("grant", GRANT).addValue("credential", CREDENTIAL).addValue("name", name)
                        .addValue("status", status)
                        .addValue("revokedAt", revokedAt == null ? null : Timestamp.from(revokedAt))
                        .addValue("expiresAt", expiresAt == null ? null : Timestamp.from(expiresAt)));
    }

    private void insertRejectRule(UUID ruleId, UUID keyId, long limit) {
        jdbc.update("""
                INSERT INTO quota_rules (id, tenant_id, scope_type, scope_id, metric, period, limit_value, warn_percent,
                    status, created_by, version, created_at, updated_at, action)
                VALUES (:id, :tenant, 'VIRTUAL_KEY', :scope, 'TOKENS', 'DAILY', :limit, 80, 'ACTIVE', :admin, 0,
                        now(), now(), 'REJECT')
                """, new MapSqlParameterSource("id", ruleId).addValue("tenant", TENANT).addValue("scope", keyId)
                .addValue("limit", limit).addValue("admin", ADMIN));
    }

    private void insertUsage(UUID keyId, long tokens) {
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, provider_request_id, virtual_key_id, project_id,
                    provider_product_id, model_id, cache_level, input_tokens, output_tokens, total_tokens,
                    latency_ms, upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at)
                VALUES (:id, :tenant, :requestId, :key, :project, :product, 'adr0029-model', 'UPSTREAM', :tokens, 0,
                        :tokens, 42, 200, TRUE, FALSE, :gatewayId, now())
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenant", TENANT)
                        .addValue("requestId", UUID.randomUUID().toString()).addValue("key", keyId)
                        .addValue("project", PROJECT).addValue("product", PRODUCT).addValue("tokens", tokens)
                        .addValue("gatewayId", UUID.randomUUID().toString()));
    }

    /** A verdict row as a previous cycle would have recorded it. */
    private void seedRecordedBlock(UUID ruleId, UUID keyId) {
        jdbc.update("""
                INSERT INTO quota_enforcement (rule_id, tenant_id, scope_type, scope_id, metric, period, window_end,
                    blocked_at, observed_used)
                VALUES (:rule, :tenant, 'VIRTUAL_KEY', :scope, 'TOKENS', 'DAILY', :windowEnd, now(), 1000)
                """, new MapSqlParameterSource("rule", ruleId).addValue("tenant", TENANT).addValue("scope", keyId)
                .addValue("windowEnd", Timestamp.from(Instant.now().plusSeconds(3_600))));
    }

    private long blockedRows(UUID ruleId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM quota_enforcement WHERE rule_id = :rule",
                new MapSqlParameterSource("rule", ruleId), Long.class);
        return count == null ? 0 : count;
    }

    private String blockedScope(UUID ruleId) {
        return jdbc.queryForObject("SELECT scope_type || '|' || scope_id FROM quota_enforcement WHERE rule_id = :rule",
                new MapSqlParameterSource("rule", ruleId), String.class);
    }

    private boolean ruleStillExists(UUID ruleId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM quota_rules WHERE id = :rule",
                new MapSqlParameterSource("rule", ruleId), Long.class);
        return count != null && count == 1;
    }

    private void reset() {
        MapSqlParameterSource tenant = new MapSqlParameterSource("tenant", TENANT);
        for (String table : List.of("usage_event", "quota_enforcement", "quota_rules", "virtual_key_models",
                "key_project_binding", "virtual_keys", "project_provider_grant_models", "project_provider_grants",
                "upstream_credential_versions", "upstream_credentials", "plan_seats", "upstream_subscriptions",
                "project_memberships", "project_repositories", "projects", "admin_audit_events", "user_sessions",
                "users")) {
            try {
                jdbc.update("DELETE FROM " + table + " WHERE tenant_id = :tenant", tenant);
            } catch (Exception ignored) {
                // Tables without a tenant_id column are cleaned by their own keys
                // below.
            }
        }
        jdbc.update("DELETE FROM provider_products WHERE id = :id", new MapSqlParameterSource("id", PRODUCT));
        jdbc.update("DELETE FROM providers WHERE id = :id", new MapSqlParameterSource("id", PROVIDER));
        jdbc.update("DELETE FROM tenants WHERE id = :id", new MapSqlParameterSource("id", TENANT));
    }
}
