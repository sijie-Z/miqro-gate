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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end contract tests for ADR-0032 Track 2 ({@code TENANT_CUSTOM}) when
 * explicitly enabled via {@code miqrokey.catalog.custom-products.enabled=true}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("ADR-0032 custom provider product API integration tests (enabled)")
class AdminCustomProductIntegrationTest {

    private static final UUID SEED_TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    static {
        AbstractControlPlaneIntegrationTest.POSTGRES.getJdbcUrl();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
        registry.add("miqrokey.catalog.custom-products.enabled", () -> "true");
        registry.add("miqrokey.control.provider-client.allowed-cidrs", () -> "93.184.216.34/32");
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
    @DisplayName("full lifecycle: create, list, snapshot, disable, enable, and audit events")
    void customProductLifecycleAndSnapshot() throws Exception {
        mockMvc.perform(get("/api/v1/admin/provider-products/capabilities").cookie(sessionCookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.customProductsEnabled").value(true));

        MvcResult created = mockMvc
                .perform(post("/api/v1/admin/provider-products/custom").cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfToken).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("productCode", "custom:vllm-lab", "displayName",
                                "Lab vLLM", "baseUrl", "https://93.184.216.34", "supportedWireProtocols",
                                List.of("OPENAI_COMPATIBLE", "GEMINI_GENERATE_CONTENT"), "authSchemeType", "header",
                                "authHeaderName", "x-goog-api-key"))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.trustTier").value("TENANT_CUSTOM"))
                .andExpect(jsonPath("$.productCode").value("custom:vllm-lab"))
                .andExpect(jsonPath("$.status").value("ACTIVE")).andReturn();
        UUID productId = UUID.fromString(
                objectMapper.readValue(created.getResponse().getContentAsString(), Map.class).get("id").toString());

        // List includes the new custom product with TENANT_CUSTOM trustTier.
        mockMvc.perform(get("/api/v1/admin/provider-products").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.productCode == 'custom:vllm-lab')].trustTier").value("TENANT_CUSTOM"));

        // Route snapshot exposes ownership while ACTIVE.
        RouteSnapshot activeSnap = new JdbcRouteSnapshotLoader(jdbc, objectMapper).load(1L, Instant.now());
        assertThat(activeSnap.isTenantCustomProduct(productId, SEED_TENANT)).isTrue();
        assertThat(activeSnap.isTenantCustomProduct(productId, UUID.randomUUID())).isFalse();

        // Update display name and base URL with optimistic version.
        mockMvc.perform(patch("/api/v1/admin/provider-products/custom/" + productId).cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("displayName", "Lab vLLM v2", "version", 0))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Lab vLLM v2"))
                .andExpect(jsonPath("$.version").value(1));

        // Disable removes it from active TENANT_CUSTOM snapshot authorization.
        mockMvc.perform(post("/api/v1/admin/provider-products/custom/" + productId + "/disable")
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"));
        RouteSnapshot disabledSnap = new JdbcRouteSnapshotLoader(jdbc, objectMapper).load(2L, Instant.now());
        assertThat(disabledSnap.isTenantCustomProduct(productId, SEED_TENANT)).isFalse();

        // Enable restores it.
        mockMvc.perform(post("/api/v1/admin/provider-products/custom/" + productId + "/enable")
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        RouteSnapshot reEnabledSnap = new JdbcRouteSnapshotLoader(jdbc, objectMapper).load(3L, Instant.now());
        assertThat(reEnabledSnap.isTenantCustomProduct(productId, SEED_TENANT)).isTrue();

        List<String> actions = jdbc.query(
                "SELECT action FROM admin_audit_events WHERE target_id = :id ORDER BY chain_position",
                new MapSqlParameterSource("id", productId), (rs, i) -> rs.getString(1));
        assertThat(actions).containsExactly("CUSTOM_PRODUCT_CREATE", "CUSTOM_PRODUCT_UPDATE", "CUSTOM_PRODUCT_DISABLE",
                "CUSTOM_PRODUCT_ENABLE");
    }

    @Test
    @DisplayName("rejects SSRF targets, non-custom prefix, invalid protocol, and unsafe auth schemes")
    void validationAndSsrfRejections() throws Exception {
        // Missing custom: prefix
        postCustom(Map.of("productCode", "openai-official", "displayName", "Bad", "baseUrl", "https://93.184.216.34",
                "supportedWireProtocols", List.of("OPENAI_COMPATIBLE"), "authSchemeType", "bearer"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CUSTOM_PRODUCT_CODE_INVALID"));

        // Plain http loopback (SSRF)
        postCustom(Map.of("productCode", "custom:ssrf-loop", "displayName", "Bad", "baseUrl", "http://127.0.0.1:8000",
                "supportedWireProtocols", List.of("OPENAI_COMPATIBLE"), "authSchemeType", "bearer"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CUSTOM_PRODUCT_URL_REJECTED"));

        // Userinfo smuggling (SSRF)
        postCustom(Map.of("productCode", "custom:ssrf-user", "displayName", "Bad", "baseUrl",
                "https://user:pass@93.184.216.34", "supportedWireProtocols", List.of("OPENAI_COMPATIBLE"),
                "authSchemeType", "bearer")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CUSTOM_PRODUCT_URL_REJECTED"));

        // Metadata link-local (SSRF)
        postCustom(Map.of("productCode", "custom:ssrf-meta", "displayName", "Bad", "baseUrl",
                "http://169.254.169.254/latest", "supportedWireProtocols", List.of("OPENAI_COMPATIBLE"),
                "authSchemeType", "bearer")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CUSTOM_PRODUCT_URL_REJECTED"));

        // Unknown protocol
        postCustom(Map.of("productCode", "custom:bad-proto", "displayName", "Bad", "baseUrl", "https://93.184.216.34",
                "supportedWireProtocols", List.of("SOAP_XML"), "authSchemeType", "bearer"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CUSTOM_PRODUCT_PROTOCOL_INVALID"));

        // Disallowed header name
        postCustom(Map.of("productCode", "custom:bad-auth", "displayName", "Bad", "baseUrl", "https://93.184.216.34",
                "supportedWireProtocols", List.of("OPENAI_COMPATIBLE"), "authSchemeType", "header", "authHeaderName",
                "x-evil-header")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CUSTOM_PRODUCT_AUTH_INVALID"));
    }

    @Test
    @DisplayName("OFFICIAL_SIGNED rows are immutable; cross-tenant and non-admin callers are denied")
    void immutabilityTenantIsolationAndRbac() throws Exception {
        UUID officialId = jdbc.queryForObject(
                "SELECT id FROM provider_products WHERE trust_tier = 'OFFICIAL_SIGNED' ORDER BY display_name LIMIT 1",
                new MapSqlParameterSource(), UUID.class);

        mockMvc.perform(patch("/api/v1/admin/provider-products/custom/" + officialId).cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken).contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\":\"Hijacked\",\"version\":0}")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("OFFICIAL_PRODUCT_IMMUTABLE"));

        mockMvc.perform(post("/api/v1/admin/provider-products/custom/" + officialId + "/disable")
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("OFFICIAL_PRODUCT_IMMUTABLE"));

        // Cross-tenant custom product is invisible (404) on GET and mutations.
        UUID otherTenant = UUID.randomUUID();
        UUID otherProvider = UUID.randomUUID();
        UUID otherProduct = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, code, name, status, version) VALUES (:id, :code, 'Other', 'ACTIVE', 0)",
                new MapSqlParameterSource("id", otherTenant).addValue("code",
                        "other-" + otherTenant.toString().substring(0, 8)));
        jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version)
                VALUES (:id, :slug, 'Custom (Other)', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", otherProvider).addValue("slug", "custom-" + otherTenant));
        jdbc.update("""
                INSERT INTO provider_products
                    (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                     supported_wire_protocols, base_url_templates, auth_scheme, implementation_status,
                     trust_tier, tenant_id, status, version)
                VALUES (:id, :providerId, 'custom:other-lab', 'Other Lab', 'PAYG', 'SINGLE_SHARED',
                        '["OPENAI_COMPATIBLE"]'::jsonb, '[{"url":"https://93.184.216.34"}]'::jsonb,
                        '{"type":"bearer"}'::jsonb, 'DOCUMENTED', 'TENANT_CUSTOM', :tenantId, 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", otherProduct).addValue("providerId", otherProvider)
                .addValue("tenantId", otherTenant));

        mockMvc.perform(get("/api/v1/admin/provider-products/" + otherProduct).cookie(sessionCookie))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PRODUCT_NOT_FOUND"));
        mockMvc.perform(post("/api/v1/admin/provider-products/custom/" + otherProduct + "/disable")
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PRODUCT_NOT_FOUND"));

        // Non-admin USER receives 403.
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

        mockMvc.perform(
                post("/api/v1/admin/provider-products/custom").cookie(userSession, userCsrf)
                        .header("X-CSRF-Token", userCsrfToken).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("productCode", "custom:nope", "displayName",
                                "Nope", "baseUrl", "https://93.184.216.34", "supportedWireProtocols",
                                List.of("OPENAI_COMPATIBLE"), "authSchemeType", "bearer"))))
                .andExpect(status().isForbidden());
    }

    private org.springframework.test.web.servlet.ResultActions postCustom(Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/admin/provider-products/custom").cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private void clean() {
        jdbc.update("DELETE FROM provider_products WHERE trust_tier = 'TENANT_CUSTOM'", new MapSqlParameterSource());
        jdbc.update("DELETE FROM providers WHERE slug LIKE 'custom-%'", new MapSqlParameterSource());
        for (String table : new String[]{"admin_audit_events", "user_sessions", "users"}) {
            try {
                jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
            } catch (Exception ignored) {
                // Canonical order.
            }
        }
        try {
            jdbc.update("DELETE FROM tenants WHERE id <> :seed", new MapSqlParameterSource("seed", SEED_TENANT));
        } catch (Exception ignored) {
            // Preserve seed tenant.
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
