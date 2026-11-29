package com.miqroera.miqrokey.controlplane.controller;

import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.LoginRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import com.miqroera.miqrokey.domain.service.PasswordHasher;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Self-service quota visibility (F04): the caller sees exactly the USER-scope
 * plans set on their own account plus the VIRTUAL_KEY-scope plans on keys they
 * own (ADR-0029 §4 step 4), with live watermarks — never another user's,
 * another user's key, or a project's rules. Watermark arithmetic itself is the
 * shared admin view path already covered by AdminQuotaRuleApiIntegrationTest.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Me quota visibility API integration tests (PostgreSQL)")
class MeQuotaApiIntegrationTest {

    static {
        AbstractControlPlaneIntegrationTest.POSTGRES.getJdbcUrl();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
        registry.add("miqrokey.bootstrap-secret-file", () -> BootstrapHelper.secretFile().toAbsolutePath().toString());
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    PasswordHasher passwordHasher;

    private Cookie adminSession;
    private Cookie adminCsrf;
    private String adminCsrfToken;
    private UUID adminUserId;
    private final UUID regularUserId = UUID.randomUUID();
    private final UUID otherUserId = UUID.randomUUID();
    private Cookie regularSession;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "adm_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        adminSession = cookie(boot, "MIQROKEY_SESSION");
        adminCsrf = cookie(boot, "MIQROKEY_CSRF");
        adminCsrfToken = adminCsrf != null ? adminCsrf.getValue() : "";
        Map<?, ?> bootBody = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        adminUserId = UUID.fromString((String) bootBody.get("userId"));
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(adminSession, adminCsrf).header("X-CSRF-Token", adminCsrfToken)
                .content(objectMapper.writeValueAsString(
                        new PasswordChangeRequest((String) bootBody.get("temporaryPassword"), "NewSecurePass1!"))))
                .andExpect(status().isOk());

        for (UUID id : new UUID[]{regularUserId, otherUserId}) {
            jdbc.update("""
                    INSERT INTO users (id, tenant_id, username, display_name, password_hash, role, status,
                                       must_change_password, version)
                    VALUES (:id, :tenantId, :username, :name, :hash, 'USER', 'ACTIVE', FALSE, 0)
                    """,
                    new MapSqlParameterSource("id", id).addValue("tenantId", tenantId())
                            .addValue("username", id.equals(regularUserId) ? "regular_user" : "other_user")
                            .addValue("name", id.equals(regularUserId) ? "Regular" : "Other")
                            .addValue("hash", passwordHasher.hash("NewSecurePass1!")));
        }
        MvcResult login = mockMvc
                .perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("regular_user", "NewSecurePass1!"))))
                .andExpect(status().isOk()).andReturn();
        regularSession = cookie(login, "MIQROKEY_SESSION");
    }

    @AfterEach
    void tearDown() {
        resetDb();
    }

    @Test
    @DisplayName("a user sees only their own USER-scope quota rules with watermarks")
    void userSeesOnlyOwnRules() throws Exception {
        // Rules on three different scopes: the caller, another user, the admin.
        putRule("USER", regularUserId, "TOKENS", "MONTHLY", 1_000_000, 80).andExpect(status().isOk());
        putRule("USER", regularUserId, "REQUESTS", "DAILY", 500, 80, "DISABLED").andExpect(status().isOk());
        putRule("USER", otherUserId, "TOKENS", "DAILY", 10, 80).andExpect(status().isOk());
        putRule("USER", adminUserId, "TOKENS", "WEEKLY", 100, 90).andExpect(status().isOk());

        MvcResult mine = mockMvc.perform(get("/api/v1/me/quota-rules").cookie(regularSession))
                .andExpect(status().isOk()).andReturn();
        java.util.List<?> items = objectMapper.readValue(mine.getResponse().getContentAsString(), java.util.List.class);
        assertThat(items).hasSize(2);
        assertThat(items).allSatisfy(item -> {
            Map<?, ?> view = (Map<?, ?>) item;
            assertThat((String) view.get("scopeId")).isEqualTo(regularUserId.toString());
            assertThat((Number) view.get("used")).isEqualTo(0);
        });
        assertThat(items).extracting(item -> (String) ((Map<?, ?>) item).get("metric"))
                .containsExactlyInAnyOrder("TOKENS", "REQUESTS");
        // DISABLED plans stay visible on the self-service view.
        assertThat(items).extracting(item -> (String) ((Map<?, ?>) item).get("status"))
                .containsExactlyInAnyOrder("ACTIVE", "DISABLED");

        // The admin's own slice likewise shows only admin-scoped rules.
        mockMvc.perform(get("/api/v1/me/quota-rules").cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].scopeId").value(adminUserId.toString()))
                .andExpect(jsonPath("$[0].warnPercent").value(90));
    }

    @Test
    @DisplayName("ADR-0029: the list adds the caller's own-key rules, never another user's key or project rules")
    void userSeesOwnKeyRulesOnly() throws Exception {
        KeyScopeFixture chain = seedKeyScopeChain();
        UUID ownKey = insertKey(chain, regularUserId, "regular-key");
        UUID otherKey = insertKey(chain, otherUserId, "other-key");

        putRule("USER", regularUserId, "TOKENS", "MONTHLY", 1_000_000, 80).andExpect(status().isOk());
        putRule("VIRTUAL_KEY", ownKey, "TOKENS", "DAILY", 500, 80).andExpect(status().isOk());
        putRule("VIRTUAL_KEY", otherKey, "TOKENS", "DAILY", 500, 80).andExpect(status().isOk());
        putRule("PROJECT", chain.projectId, "REQUESTS", "DAILY", 100, 80).andExpect(status().isOk());

        // A rule whose scope_id resolves to no key of this tenant (a foreign key id
        // is indistinguishable from a missing one) can only arise by direct DB write
        // today; it must still not leak into any user's self-service slice.
        UUID strayScopeId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO quota_rules
                    (id, tenant_id, scope_type, scope_id, metric, period, limit_value, warn_percent, status,
                     created_by, version, created_at, updated_at, action)
                VALUES (:id, :tenantId, 'VIRTUAL_KEY', :scopeId, 'TOKENS', 'WEEKLY', 999, 80, 'ACTIVE', :adminId,
                        0, now(), now(), 'ALERT')
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId())
                .addValue("scopeId", strayScopeId).addValue("adminId", adminUserId));

        MvcResult mine = mockMvc.perform(get("/api/v1/me/quota-rules").cookie(regularSession))
                .andExpect(status().isOk()).andReturn();
        java.util.List<?> items = objectMapper.readValue(mine.getResponse().getContentAsString(), java.util.List.class);

        // Exactly the USER rule on the caller plus the VIRTUAL_KEY rule on the key
        // the caller owns; the other user's key rule and the project rule must not
        // leak into the self-service slice.
        assertThat(items).hasSize(2);
        assertThat(items).extracting(item -> (String) ((Map<?, ?>) item).get("scopeType"))
                .containsExactlyInAnyOrder("USER", "VIRTUAL_KEY");
        Map<?, ?> keyRule = items.stream().map(item -> (Map<?, ?>) item)
                .filter(view -> "VIRTUAL_KEY".equals(view.get("scopeType"))).findFirst().orElseThrow();
        assertThat(keyRule.get("scopeId")).isEqualTo(ownKey.toString());
        assertThat(keyRule.get("scopeName")).isEqualTo("regular-key");
        assertThat(items).noneMatch(item -> otherKey.toString().equals(((Map<?, ?>) item).get("scopeId")));
        assertThat(items).noneMatch(item -> chain.projectId.toString().equals(((Map<?, ?>) item).get("scopeId")));
        assertThat(items).noneMatch(item -> strayScopeId.toString().equals(((Map<?, ?>) item).get("scopeId")));
    }

    @Test
    @DisplayName("anonymous callers are rejected; empty rules return an empty list")
    void permissionsAndEmptyState() throws Exception {
        mockMvc.perform(get("/api/v1/me/quota-rules")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/me/quota-rules").cookie(regularSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private UUID tenantId() {
        return UUID.fromString("00000000-0000-0000-0000-000000000001");
    }

    private record KeyScopeFixture(UUID projectId, UUID grantId, UUID credentialId) {
    }

    /**
     * Minimal provider → project → grant chain so virtual_keys rows are FK-legal.
     */
    private KeyScopeFixture seedKeyScopeChain() {
        UUID providerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID credentialId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version)
                VALUES (:id, 'me-quota-provider', 'Me Quota Provider', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", providerId));
        jdbc.update("""
                INSERT INTO provider_products
                    (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                     supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                VALUES (:id, :providerId, 'me-quota-product', 'Me Quota Product', 'PAYG', 'SINGLE_SHARED',
                        '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
                """, new MapSqlParameterSource("id", productId).addValue("providerId", providerId));
        jdbc.update("""
                INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                VALUES (:id, :tenantId, 'SELF-P1', 'Self Service Project', 'ACTIVE', 'self-service', 0)
                """, new MapSqlParameterSource("id", projectId).addValue("tenantId", tenantId()));
        jdbc.update("""
                INSERT INTO upstream_subscriptions
                    (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                VALUES (:id, :tenantId, :productId, 'Me Quota Sub', 'PAYG', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", subscriptionId).addValue("tenantId", tenantId())
                .addValue("productId", productId));
        jdbc.update("""
                INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                VALUES (:id, :tenantId, :subscriptionId, 'Me Quota Cred', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", credentialId).addValue("tenantId", tenantId())
                .addValue("subscriptionId", subscriptionId));
        jdbc.update("""
                INSERT INTO project_provider_grants
                    (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by,
                     version)
                VALUES (:id, :tenantId, :projectId, :productId, :credentialId, 'ACTIVE', :adminId, 0)
                """,
                new MapSqlParameterSource("id", grantId).addValue("tenantId", tenantId())
                        .addValue("projectId", projectId).addValue("productId", productId)
                        .addValue("credentialId", credentialId).addValue("adminId", adminUserId));
        return new KeyScopeFixture(projectId, grantId, credentialId);
    }

    /**
     * A key owned by {@code ownerId}; direct JDBC keeps the test focused on the
     * list.
     */
    private UUID insertKey(KeyScopeFixture chain, UUID ownerId, String name) {
        UUID keyId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO virtual_keys
                    (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id, project_id,
                     grant_id, upstream_credential_id, purpose, name, cache_policy, status, created_at, version)
                VALUES (:id, :tenantId, :publicId, decode('c0ffee', 'hex'), 'mk_self', 'Zq9X', :ownerId,
                        :projectId, :grantId, :credentialId, 'CLAUDE_CODE', :name, 'DISABLED', 'ACTIVE', now(), 0)
                """,
                new MapSqlParameterSource("id", keyId).addValue("tenantId", tenantId())
                        .addValue("publicId", "pk-self-" + keyId).addValue("ownerId", ownerId)
                        .addValue("projectId", chain.projectId()).addValue("grantId", chain.grantId())
                        .addValue("credentialId", chain.credentialId()).addValue("name", name));
        return keyId;
    }

    private org.springframework.test.web.servlet.ResultActions putRule(String scopeType, UUID scopeId, String metric,
            String period, long limitValue, int warnPercent) throws Exception {
        return putRule(scopeType, scopeId, metric, period, limitValue, warnPercent, null);
    }

    private org.springframework.test.web.servlet.ResultActions putRule(String scopeType, UUID scopeId, String metric,
            String period, long limitValue, int warnPercent, String status) throws Exception {
        StringBuilder body = new StringBuilder("{\"scopeType\":\"").append(scopeType).append("\",\"scopeId\":\"")
                .append(scopeId).append("\",\"metric\":\"").append(metric).append("\",\"period\":\"").append(period)
                .append("\",\"limitValue\":").append(limitValue).append(",\"warnPercent\":").append(warnPercent);
        if (status != null) {
            body.append(",\"status\":\"").append(status).append('"');
        }
        return mockMvc.perform(
                put("/api/v1/admin/quota-rules").cookie(adminSession, adminCsrf).header("X-CSRF-Token", adminCsrfToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body.append('}').toString()));
    }

    private void resetDb() {
        for (String table : java.util.List.of("webhook_delivery_attempts", "alert_events", "alert_rules",
                "webhook_endpoints", "usage_event", "price_snapshot", "quota_rules", "quota_default_template",
                "virtual_key_models", "key_project_binding", "model_approval", "virtual_keys",
                "project_provider_grant_models", "project_provider_grants", "unattributed_policy",
                "upstream_credential_versions", "upstream_credentials", "plan_seats", "upstream_subscriptions",
                "project_memberships", "project_repositories", "projects", "provider_products", "providers",
                "admin_audit_events", "user_sessions", "users")) {
            try {
                jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
            } catch (Exception ignored) {
                // Child-first order above covers the canonical FK set.
            }
        }
    }

    private static Cookie cookie(MvcResult r, String name) {
        if (r.getResponse().getCookies() == null)
            return null;
        for (Cookie c : r.getResponse().getCookies())
            if (name.equals(c.getName()))
                return c;
        return null;
    }

    static class BootstrapHelper {
        static final java.nio.file.Path SECRET_FILE;
        static final String SECRET = "test-bootstrap-secret-min-16chars";
        static {
            try {
                SECRET_FILE = java.nio.file.Files.createTempFile("bootstrap-secret", ".txt");
                java.nio.file.Files.writeString(SECRET_FILE, SECRET);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        static java.nio.file.Path secretFile() {
            return SECRET_FILE;
        }
        static String secret() {
            return SECRET;
        }
    }
}
