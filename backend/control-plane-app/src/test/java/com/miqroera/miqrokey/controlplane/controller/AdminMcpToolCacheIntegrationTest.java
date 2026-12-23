package com.miqroera.miqrokey.controlplane.controller;

import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.LoginRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import com.miqroera.miqrokey.route.JdbcRouteSnapshotLoader;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end PostgreSQL verification of ADR-0031 D6 per-tool read-only gateway
 * cache policy: V91 CHECK constraints, GET/PUT cache-policy, audit event,
 * RouteSnapshot loading, and RBAC (403 for non-admin {@code USER}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("ADR-0031 D6 MCP tool cache policy API integration tests (PostgreSQL)")
class AdminMcpToolCacheIntegrationTest {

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
    @DisplayName("configures read-only cache policy, enforces TTL constraint, audits, and loads into RouteSnapshot")
    void configuresCachePolicyAndLoadsSnapshot() throws Exception {
        UUID serviceId = insertService("svc-cache-" + UUID.randomUUID().toString().substring(0, 6));
        UUID toolId = insertTool(serviceId, "lookup_docs");
        String base = "/api/v1/admin/mcp-services/" + serviceId + "/tools/" + toolId + "/cache-policy";

        // Default OFF
        mockMvc.perform(get(base).cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.cacheableReadOnly").value(false))
                .andExpect(jsonPath("$.cacheTtlSeconds").value(0));

        // API rejects enabling without positive TTL
        mockMvc.perform(put(base).contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("cacheableReadOnly", true, "cacheTtlSeconds", 0))))
                .andExpect(status().isBadRequest());

        // DB CHECK constraint also fails closed
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE mcp_tools SET cacheable_read_only = true, cache_ttl_seconds = 0 WHERE id = :id",
                new MapSqlParameterSource("id", toolId))).isInstanceOf(Exception.class);

        // Enable with valid TTL
        mockMvc.perform(put(base).contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("cacheableReadOnly", true, "cacheTtlSeconds", 45))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cacheableReadOnly").value(true))
                .andExpect(jsonPath("$.cacheTtlSeconds").value(45));

        Integer auditCount = jdbc.queryForObject(
                "SELECT count(*) FROM admin_audit_events WHERE action = 'MCP_TOOL_CACHE_UPDATE' AND target_id = :id",
                new MapSqlParameterSource("id", toolId), Integer.class);
        assertThat(auditCount).isEqualTo(1);

        // Route snapshot sees the attested policy
        RouteSnapshot snapshot = new JdbcRouteSnapshotLoader(jdbc, objectMapper).load(1L, java.time.Instant.now());
        RouteSnapshot.McpServerRecord server = snapshot
                .mcpService(jdbc.queryForObject("SELECT name FROM mcp_services WHERE id = :id",
                        new MapSqlParameterSource("id", serviceId), String.class));
        assertThat(server).isNotNull();
        RouteSnapshot.McpToolRecord toolRecord = server.tool("lookup_docs");
        assertThat(toolRecord).isNotNull();
        assertThat(toolRecord.cacheableReadOnly()).isTrue();
        assertThat(toolRecord.cacheTtlSeconds()).isEqualTo(45);

        // Disable resets TTL to 0
        mockMvc.perform(put(base).contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("cacheableReadOnly", false, "cacheTtlSeconds", 45))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cacheableReadOnly").value(false))
                .andExpect(jsonPath("$.cacheTtlSeconds").value(0));
    }

    @Test
    @DisplayName("non-admin USER receives 403 on MCP tool cache-policy endpoints")
    void nonAdminForbidden() throws Exception {
        UUID serviceId = insertService("svc-rbac-" + UUID.randomUUID().toString().substring(0, 6));
        UUID toolId = insertTool(serviceId, "lookup_docs");
        String base = "/api/v1/admin/mcp-services/" + serviceId + "/tools/" + toolId + "/cache-policy";

        String username = "usr_" + UUID.randomUUID().toString().substring(0, 8);
        MvcResult createdUser = mockMvc
                .perform(post("/api/v1/admin/users").contentType(MediaType.APPLICATION_JSON)
                        .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(
                                Map.of("username", username, "displayName", "User", "role", "USER"))))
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

        mockMvc.perform(get(base).cookie(userSession)).andExpect(status().isForbidden());
    }

    private UUID insertService(String name) {
        UUID id = UUID.randomUUID();
        UUID adminId = jdbc.queryForObject("SELECT id FROM users ORDER BY created_at LIMIT 1",
                new MapSqlParameterSource(), UUID.class);
        jdbc.update("""
                INSERT INTO mcp_services (id, tenant_id, name, description, endpoint, transport, status, version,
                                          created_by, created_at, updated_at)
                VALUES (:id, :tenantId, :name, :name, 'https://mcp.example.com/mcp', 'STREAMABLE_HTTP', 'ONLINE', 0,
                        :createdBy, now(), now())
                """, new MapSqlParameterSource("id", id).addValue("tenantId", SEED_TENANT).addValue("name", name)
                .addValue("createdBy", adminId));
        return id;
    }

    private UUID insertTool(UUID serviceId, String toolName) {
        UUID id = UUID.randomUUID();
        UUID adminId = jdbc.queryForObject("SELECT id FROM users ORDER BY created_at LIMIT 1",
                new MapSqlParameterSource(), UUID.class);
        jdbc.update("""
                INSERT INTO mcp_tools (id, tenant_id, mcp_service_id, tool_name, description, method, path, status,
                                       version, created_by, created_at, updated_at)
                VALUES (:id, :tenantId, :serviceId, :toolName, 'Read-only lookup', 'GET', '/lookup', 'ENABLED', 0,
                        :createdBy, now(), now())
                """, new MapSqlParameterSource("id", id).addValue("tenantId", SEED_TENANT)
                .addValue("serviceId", serviceId).addValue("toolName", toolName).addValue("createdBy", adminId));
        return id;
    }

    private void clean() {
        for (String table : new String[]{"mcp_tools", "mcp_services", "admin_audit_events", "user_sessions", "users"}) {
            try {
                jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
            } catch (Exception ignored) {
                // Canonical order.
            }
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
