package com.miqroera.miqrokey.controlplane.controller;

import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.LoginRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end verification of ADR-0031 D7a per-project cache invalidation: L2
 * rows are expired rather than deleted (preserving ROI audit joins),
 * {@code PROJECT_CACHE_INVALIDATE} audit rows are recorded, {@code pg_notify}
 * delivers {@code <tenantId>:<projectId>} AFTER_COMMIT, unknown/cross-tenant
 * projects return 404, and non-admin {@code USER} callers receive 403.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Admin project cache invalidation API integration tests (PostgreSQL)")
class AdminProjectCacheInvalidationIntegrationTest {

    private static final UUID SEED_TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    static {
        AbstractControlPlaneIntegrationTest.POSTGRES.getJdbcUrl();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
        registry.add("miqrokey.bootstrap-secret-file",
                () -> AdminProviderApiIntegrationTest.BootstrapHelper.secretFile().toAbsolutePath().toString());
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    NamedParameterJdbcTemplate jdbc;

    private Cookie sessionCookie;
    private Cookie csrfCookie;
    private String csrfToken;

    @BeforeEach
    void setUp() throws Exception {
        clean();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(
                                AdminProviderApiIntegrationTest.BootstrapHelper.secret(), "root", "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        sessionCookie = cookie(boot, "MIQROKEY_SESSION");
        csrfCookie = cookie(boot, "MIQROKEY_CSRF");
        csrfToken = csrfCookie != null ? csrfCookie.getValue() : "";
        Map<?, ?> body = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(
                        new PasswordChangeRequest((String) body.get("temporaryPassword"), "NewSecurePass1!"))))
                .andExpect(status().isOk());
    }

    @AfterEach
    void tearDown() {
        clean();
    }

    @Test
    @DisplayName("invalidates project cache preserving ROI rows, emits audit event, and broadcasts pg_notify")
    void invalidateProjectCacheHappyPathAndNotification() throws Exception {
        UUID projectId = seedProjectWithCacheEntry();

        try (Connection listenConn = DriverManager.getConnection(
                AbstractControlPlaneIntegrationTest.POSTGRES.getJdbcUrl(),
                AbstractControlPlaneIntegrationTest.POSTGRES.getUsername(),
                AbstractControlPlaneIntegrationTest.POSTGRES.getPassword());
                Statement st = listenConn.createStatement()) {
            st.execute("LISTEN miqrokey_cache_invalidate");

            mockMvc.perform(post("/api/v1/admin/projects/" + projectId + "/cache/invalidate")
                    .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.projectId").value(projectId.toString()))
                    .andExpect(jsonPath("$.expiredEntries").value(1));

            PGNotification[] notifications = listenConn.unwrap(PGConnection.class).getNotifications(5000);
            assertThat(notifications).isNotNull().hasSize(1);
            assertThat(notifications[0].getName()).isEqualTo("miqrokey_cache_invalidate");
            assertThat(notifications[0].getParameter()).isEqualTo(SEED_TENANT + ":" + projectId);
        }

        // L2 row stays intact for ROI joins, with expires_at moved to <= now().
        Integer totalRows = jdbc.queryForObject("SELECT count(*) FROM cache_entry WHERE project_id = :projectId",
                new MapSqlParameterSource("projectId", projectId), Integer.class);
        assertThat(totalRows).isEqualTo(1);
        Integer expiredRows = jdbc.queryForObject(
                "SELECT count(*) FROM cache_entry WHERE project_id = :projectId AND expires_at <= now()",
                new MapSqlParameterSource("projectId", projectId), Integer.class);
        assertThat(expiredRows).isEqualTo(1);

        // Audit record persists expected action and summary.
        String changeSummary = jdbc.queryForObject(
                "SELECT change_summary::text FROM admin_audit_events "
                        + "WHERE action = 'PROJECT_CACHE_INVALIDATE' AND target_id = :projectId",
                new MapSqlParameterSource("projectId", projectId), String.class);
        assertThat(changeSummary).contains("\"expiredEntries\"").contains("1");
    }

    @Test
    @DisplayName("unknown or cross-tenant project returns 404 PROJECT_NOT_FOUND")
    void unknownAndCrossTenantProjectsReturn404() throws Exception {
        UUID unknownId = UUID.randomUUID();
        mockMvc.perform(post("/api/v1/admin/projects/" + unknownId + "/cache/invalidate")
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROJECT_NOT_FOUND"));

        UUID otherTenant = UUID.randomUUID();
        UUID foreignProject = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO tenants (id, code, name, status, version) VALUES (:id, :code, 'Other Tenant', 'ACTIVE', 0)",
                new MapSqlParameterSource("id", otherTenant).addValue("code",
                        "other-" + otherTenant.toString().substring(0, 8)));
        jdbc.update("""
                INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                VALUES (:id, :tenantId, 'OTHER', 'Other Project', 'ACTIVE', 'other-proj', 0)
                """, new MapSqlParameterSource("id", foreignProject).addValue("tenantId", otherTenant));

        mockMvc.perform(post("/api/v1/admin/projects/" + foreignProject + "/cache/invalidate")
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROJECT_NOT_FOUND"));
    }

    @Test
    @DisplayName("non-admin USER receives 403 on project cache invalidation")
    void nonAdminUserForbidden() throws Exception {
        UUID projectId = seedProjectWithCacheEntry();

        String username = "usr_" + UUID.randomUUID().toString().substring(0, 8);
        MvcResult createdUser = mockMvc
                .perform(post("/api/v1/admin/users").contentType(MediaType.APPLICATION_JSON)
                        .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "displayName", "Normal User", "role", "USER"))))
                .andExpect(status().isOk()).andReturn();
        String tempPass = objectMapper.readValue(createdUser.getResponse().getContentAsString(), Map.class)
                .get("temporaryPassword").toString();

        MvcResult login = mockMvc
                .perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, tempPass))))
                .andExpect(status().isOk()).andReturn();
        Cookie userSession = cookie(login, "MIQROKEY_SESSION");
        Cookie userCsrf = cookie(login, "MIQROKEY_CSRF");
        String userCsrfToken = userCsrf != null ? userCsrf.getValue() : "";
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(userSession, userCsrf).header("X-CSRF-Token", userCsrfToken)
                .content(objectMapper.writeValueAsString(new PasswordChangeRequest(tempPass, "UserSecurePass1!"))))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/admin/projects/" + projectId + "/cache/invalidate").cookie(userSession, userCsrf)
                .header("X-CSRF-Token", userCsrfToken)).andExpect(status().isForbidden());
    }

    // ------------------------------------------------------------------

    private UUID seedProjectWithCacheEntry() {
        UUID adminId = jdbc.queryForObject("SELECT id FROM users ORDER BY created_at LIMIT 1",
                new MapSqlParameterSource(), UUID.class);
        UUID productId = jdbc.queryForObject("SELECT id FROM provider_products ORDER BY display_name LIMIT 1",
                new MapSqlParameterSource(), UUID.class);
        UUID projectId = UUID.randomUUID();
        UUID subscriptionId = UUID.randomUUID();
        UUID credentialId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();
        UUID virtualKeyId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                VALUES (:id, :tenantId, 'CACHE', 'Cache Project', 'ACTIVE', 'cache-proj', 0)
                """, new MapSqlParameterSource("id", projectId).addValue("tenantId", SEED_TENANT));
        jdbc.update("""
                INSERT INTO upstream_subscriptions
                    (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                VALUES (:id, :tenantId, :productId, 'Cache Sub', 'PAYG', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", subscriptionId).addValue("tenantId", SEED_TENANT)
                .addValue("productId", productId));
        jdbc.update("""
                INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                VALUES (:id, :tenantId, :subscriptionId, 'Cache Cred', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", credentialId).addValue("tenantId", SEED_TENANT)
                .addValue("subscriptionId", subscriptionId));
        jdbc.update(
                """
                        INSERT INTO project_provider_grants
                            (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by, version)
                        VALUES (:id, :tenantId, :projectId, :productId, :credentialId, 'ACTIVE', :adminId, 0)
                        """,
                new MapSqlParameterSource("id", grantId).addValue("tenantId", SEED_TENANT)
                        .addValue("projectId", projectId).addValue("productId", productId)
                        .addValue("credentialId", credentialId).addValue("adminId", adminId));
        jdbc.update("""
                INSERT INTO virtual_keys
                    (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id,
                     project_id, grant_id, upstream_credential_id, purpose, name, status, version)
                VALUES (:id, :tenantId, :pkId, :digest, 'mqk_live_test', '0001', :userId,
                        :projectId, :grantId, :credentialId, 'CLAUDE_CODE', 'cache-test-key', 'ACTIVE', 0)
                """,
                new MapSqlParameterSource("id", virtualKeyId).addValue("tenantId", SEED_TENANT)
                        .addValue("pkId", UUID.randomUUID().toString().replace("-", "").substring(0, 22))
                        .addValue("digest", new byte[32]).addValue("userId", adminId).addValue("projectId", projectId)
                        .addValue("grantId", grantId).addValue("credentialId", credentialId));
        jdbc.update("""
                INSERT INTO cache_entry
                    (id, tenant_id, cache_key, virtual_key_id, project_id, provider_product_id,
                     model_id, status_code, content_type, body, expires_at)
                VALUES (:id, :tenantId, :cacheKey, :vkId, :projectId, :productId,
                        'claude-sonnet-4-6', 200, 'application/json', :body, now() + interval '1 hour')
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", SEED_TENANT)
                .addValue("cacheKey", "test-key".getBytes(StandardCharsets.UTF_8)).addValue("vkId", virtualKeyId)
                .addValue("projectId", projectId).addValue("productId", productId)
                .addValue("body", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));
        return projectId;
    }

    private void clean() {
        for (String table : new String[]{"cache_hit_event", "cache_entry", "agents", "usage_event",
                "virtual_key_models", "key_project_binding", "model_approval", "virtual_keys",
                "project_provider_grant_models", "project_provider_grants", "unattributed_policy",
                "upstream_credential_versions", "upstream_credentials", "quota_snapshots", "plan_seats",
                "upstream_subscriptions", "project_repositories", "projects", "user_sessions", "users",
                "admin_audit_events"}) {
            try {
                jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
            } catch (Exception ignored) {
                // Ordering covers the canonical FK set.
            }
        }
        try {
            jdbc.update("DELETE FROM tenants WHERE id <> :seed", new MapSqlParameterSource("seed", SEED_TENANT));
        } catch (Exception ignored) {
            // Seed tenant stays intact.
        }
    }

    private static Cookie cookie(MvcResult result, String name) {
        if (result.getResponse().getCookies() == null) {
            return null;
        }
        for (Cookie c : result.getResponse().getCookies()) {
            if (name.equals(c.getName())) {
                return c;
            }
        }
        return null;
    }
}
