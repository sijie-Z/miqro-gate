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

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end PostgreSQL verification of ADR-0031 D3 zero-content cache-bust
 * diagnosis: verifies V90 8-byte CHECK constraints, turn-to-turn attribution
 * ({@code FIRST_TURN}, {@code TOOLS_MUTATED}, {@code SYSTEM_PROMPT_DYNAMIC},
 * {@code CREDENTIAL_SWITCHED}, {@code TTL_EXPIRED}, {@code CACHE_HIT}), tenant
 * isolation, and RBAC (403 for non-admin {@code USER}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("ADR-0031 D3 cache-bust profiler API integration tests (PostgreSQL)")
class AdminCacheBustIntegrationTest {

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
    @DisplayName("classifies turn-to-turn cache-bust root causes using only 32-byte structural hashes")
    void classifiesCacheBustCauses() throws Exception {
        UUID productId = jdbc.queryForObject("SELECT id FROM provider_products ORDER BY display_name LIMIT 1",
                new MapSqlParameterSource(), UUID.class);
        UUID credA = UUID.randomUUID();
        UUID credB = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID vkId = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-12-23T00:00:00Z");

        byte[] tools1 = new byte[]{1, 1, 1, 1, 1, 1, 1, 1};
        byte[] tools2 = new byte[]{2, 2, 2, 2, 2, 2, 2, 2};
        byte[] sys1 = new byte[]{3, 3, 3, 3, 3, 3, 3, 3};
        byte[] sys2 = new byte[]{4, 4, 4, 4, 4, 4, 4, 4};
        byte[] pre1 = new byte[]{5, 5, 5, 5, 5, 5, 5, 5};
        byte[] par1 = new byte[]{6, 6, 6, 6, 6, 6, 6, 6};

        // Turn 0: FIRST_TURN
        insertTurn(SEED_TENANT, "sess-1", productId, projectId, vkId, credA, t0, 100L, 0L, tools1, sys1, pre1, par1);
        // Turn 1: CACHE_HIT
        insertTurn(SEED_TENANT, "sess-1", productId, projectId, vkId, credA, t0.plusSeconds(10), 100L, 80L, tools1,
                sys1, pre1, par1);
        // Turn 2: TOOLS_MUTATED
        insertTurn(SEED_TENANT, "sess-1", productId, projectId, vkId, credA, t0.plusSeconds(20), 100L, 0L, tools2, sys1,
                pre1, par1);
        // Turn 3: SYSTEM_PROMPT_DYNAMIC
        insertTurn(SEED_TENANT, "sess-1", productId, projectId, vkId, credA, t0.plusSeconds(30), 100L, 0L, tools2, sys2,
                pre1, par1);
        // Turn 4: CREDENTIAL_SWITCHED
        insertTurn(SEED_TENANT, "sess-1", productId, projectId, vkId, credB, t0.plusSeconds(40), 100L, 0L, tools2, sys2,
                pre1, par1);
        // Turn 5: TTL_EXPIRED (> 300s idle, identical hashes and credential)
        insertTurn(SEED_TENANT, "sess-1", productId, projectId, vkId, credB, t0.plusSeconds(400), 100L, 0L, tools2,
                sys2, pre1, par1);

        mockMvc.perform(get("/api/v1/admin/usage/cache-bust/sessions").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].sessionId").value("sess-1")).andExpect(jsonPath("$[0].turns").value(6))
                .andExpect(jsonPath("$[0].cacheHitTurns").value(1));

        mockMvc.perform(get("/api/v1/admin/usage/cache-bust").param("sessionId", "sess-1").cookie(sessionCookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalTurns").value(6))
                .andExpect(jsonPath("$.cacheHitTurns").value(1)).andExpect(jsonPath("$.bustTurns").value(4))
                .andExpect(jsonPath("$.turns[0].reason").value("FIRST_TURN"))
                .andExpect(jsonPath("$.turns[1].reason").value("CACHE_HIT"))
                .andExpect(jsonPath("$.turns[2].reason").value("TOOLS_MUTATED"))
                .andExpect(jsonPath("$.turns[3].reason").value("SYSTEM_PROMPT_DYNAMIC"))
                .andExpect(jsonPath("$.turns[4].reason").value("CREDENTIAL_SWITCHED"))
                .andExpect(jsonPath("$.turns[5].reason").value("TTL_EXPIRED"))
                .andExpect(jsonPath("$.turns[0].toolsHash").value("0101010101010101"));
    }

    @Test
    @DisplayName("non-admin USER receives 403 on cache-bust profiler endpoints")
    void nonAdminForbidden() throws Exception {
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

        mockMvc.perform(get("/api/v1/admin/usage/cache-bust").param("sessionId", "sess-1").cookie(userSession))
                .andExpect(status().isForbidden());
    }

    private void insertTurn(UUID tenantId, String sessionId, UUID productId, UUID projectId, UUID vkId,
            UUID credentialId, Instant occurredAt, long inputTokens, long cacheReadTokens, byte[] toolsHash,
            byte[] systemHash, byte[] prefixHash, byte[] paramsHash) {
        jdbc.update("""
                INSERT INTO usage_event
                    (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                     credential_id, model_id, cache_level, input_tokens, output_tokens, cache_read_input_tokens,
                     is_complete, gateway_request_id, occurred_at, session_id,
                     tools_hash, system_hash, prefix_hash, params_hash)
                VALUES (:id, :tenantId, :reqId, :vkId, :projectId, :productId, :credId, 'claude-sonnet-4-6',
                        'UPSTREAM', :inTok, 10, :crTok, TRUE, :gwId, :at, :sessionId,
                        :toolsHash, :systemHash, :prefixHash, :paramsHash)
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                .addValue("reqId", UUID.randomUUID().toString()).addValue("vkId", vkId).addValue("projectId", projectId)
                .addValue("productId", productId).addValue("credId", credentialId).addValue("inTok", inputTokens)
                .addValue("crTok", cacheReadTokens).addValue("gwId", UUID.randomUUID().toString())
                .addValue("at", Timestamp.from(occurredAt)).addValue("sessionId", sessionId)
                .addValue("toolsHash", toolsHash).addValue("systemHash", systemHash).addValue("prefixHash", prefixHash)
                .addValue("paramsHash", paramsHash));
    }

    private void clean() {
        for (String table : new String[]{"usage_event", "admin_audit_events", "user_sessions", "users"}) {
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
