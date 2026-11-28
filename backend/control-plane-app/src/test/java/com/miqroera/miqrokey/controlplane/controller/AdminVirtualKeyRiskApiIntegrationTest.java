package com.miqroera.miqrokey.controlplane.controller;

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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin Virtual Key risk inventory against real PostgreSQL. The clock is pinned
 * to {@link #FIXED_NOW} so the day boundaries are exact: STALE is strictly
 * before {@code now - staleDays}, EXPIRING_SOON is inclusive at
 * {@code now + 7 days}. Without the fixed clock a seeded "exactly 90 days ago"
 * row would already be a millisecond past the cutoff by the time the request
 * runs, and the test could not tell {@code <} from {@code <=}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Admin Virtual Key risk inventory integration tests (PostgreSQL)")
class AdminVirtualKeyRiskApiIntegrationTest {

    static final Instant FIXED_NOW = Instant.parse("2026-11-29T12:00:00Z");

    /**
     * Replaces the application clock for this context only.
     *
     * <p>
     * Deliberately not a nested {@code @TestConfiguration} bean: a bean definition
     * inside a component-scanned package is reachable from other contexts that
     * share the scan (the application smoke test's did), and creating it touched
     * this class's container-backed static state — which fails wherever Docker is
     * absent. A bean override affects exactly the contexts that ask for it.
     * </p>
     */
    @MockitoBean
    Clock clock;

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
    private Cookie userSession;
    private final Fixture fx = new Fixture();

    @BeforeEach
    void setUp() throws Exception {
        // Pinned so the exact day boundaries are decidable: a seeded "exactly 90
        // days ago" row would otherwise drift past the cutoff between seeding and
        // the request, and the test could not tell `<` from `<=`.
        when(clock.instant()).thenReturn(FIXED_NOW);
        fx.reset();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "adm_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        Cookie adminCsrf = cookie(boot, "MIQROKEY_CSRF");
        adminSession = cookie(boot, "MIQROKEY_SESSION");
        Map<?, ?> bootBody = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        String tempPassword = (String) bootBody.get("temporaryPassword");
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(adminSession, adminCsrf).header("X-CSRF-Token", adminCsrf != null ? adminCsrf.getValue() : "")
                .content(objectMapper.writeValueAsString(new PasswordChangeRequest(tempPassword, "NewSecurePass1!"))))
                .andExpect(status().isOk());

        fx.insertCatalogAndGrant();
        fx.insertOwner("NewSecurePass1!");
        MvcResult login = mockMvc
                .perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("key_owner", "NewSecurePass1!"))))
                .andExpect(status().isOk()).andReturn();
        userSession = cookie(login, "MIQROKEY_SESSION");
    }

    @AfterEach
    void tearDown() {
        fx.reset();
    }

    @Test
    @DisplayName("four risk shapes are listed, healthy keys are hidden, counts stay self-consistent")
    void listsRiskShapesAndHidesHealthyKeys() throws Exception {
        UUID never = fx.insertKey("never-expires", FIXED_NOW.minus(Duration.ofDays(40)),
                FIXED_NOW.minus(Duration.ofDays(1)), null, "ACTIVE");
        UUID staleByUse = fx.insertKey("stale-100d", FIXED_NOW.minus(Duration.ofDays(30)),
                FIXED_NOW.minus(Duration.ofDays(100)), FIXED_NOW.plus(Duration.ofDays(100)), "ACTIVE");
        UUID staleNeverUsed = fx.insertKey("never-used", FIXED_NOW.minus(Duration.ofDays(20)), null,
                FIXED_NOW.plus(Duration.ofDays(100)), "ACTIVE");
        UUID expiring = fx.insertKey("expiring-3d", FIXED_NOW.minus(Duration.ofDays(10)),
                FIXED_NOW.minus(Duration.ofDays(1)), FIXED_NOW.plus(Duration.ofDays(3)), "ACTIVE");
        fx.insertKey("healthy", FIXED_NOW.minus(Duration.ofDays(50)), FIXED_NOW.minus(Duration.ofDays(1)),
                FIXED_NOW.plus(Duration.ofDays(100)), "ACTIVE");

        MvcResult result = mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.generatedAt").value(FIXED_NOW.toString()))
                .andExpect(jsonPath("$.staleDays").value(90)).andExpect(jsonPath("$.totalActive").value(5))
                .andExpect(jsonPath("$.neverExpires").value(1)).andExpect(jsonPath("$.stale").value(2))
                .andExpect(jsonPath("$.expiringSoon").value(1)).andExpect(jsonPath("$.keys.length()").value(4))
                // Oldest first: the response is ordered by createdAt ASC.
                .andExpect(jsonPath("$.keys[0].id").value(never.toString()))
                .andExpect(jsonPath("$.keys[0].risks", contains("NEVER_EXPIRES")))
                .andExpect(jsonPath("$.keys[1].id").value(staleByUse.toString()))
                .andExpect(jsonPath("$.keys[1].risks", contains("STALE")))
                .andExpect(jsonPath("$.keys[2].id").value(staleNeverUsed.toString()))
                .andExpect(jsonPath("$.keys[2].risks", contains("STALE")))
                .andExpect(jsonPath("$.keys[2].lastUsedAt").value(nullValue()))
                .andExpect(jsonPath("$.keys[3].id").value(expiring.toString()))
                .andExpect(jsonPath("$.keys[3].risks", contains("EXPIRING_SOON")))
                .andExpect(jsonPath("$.keys[0].username").value("key_owner"))
                .andExpect(jsonPath("$.keys[0].projectName").value("Project One"))
                .andExpect(jsonPath("$.keys[0].purpose").value("CLAUDE_CODE")).andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        long neverCount = 0;
        long staleCount = 0;
        long expiringCount = 0;
        for (JsonNode key : body.path("keys")) {
            for (JsonNode risk : key.path("risks")) {
                switch (risk.asText()) {
                    case "NEVER_EXPIRES" -> neverCount++;
                    case "STALE" -> staleCount++;
                    case "EXPIRING_SOON" -> expiringCount++;
                    default -> throw new AssertionError("unknown risk code: " + risk.asText());
                }
            }
        }
        assertThat(neverCount).isEqualTo(body.path("neverExpires").asLong());
        assertThat(staleCount).isEqualTo(body.path("stale").asLong());
        assertThat(expiringCount).isEqualTo(body.path("expiringSoon").asLong());
        assertThat((long) body.path("keys").size()).isLessThanOrEqualTo(body.path("totalActive").asLong());
    }

    @Test
    @DisplayName("exactly staleDays old is not STALE; exactly 7 days out is EXPIRING_SOON")
    void exactBoundaries() throws Exception {
        fx.insertKey("exact-90d", FIXED_NOW.minus(Duration.ofDays(10)), FIXED_NOW.minus(Duration.ofDays(90)),
                FIXED_NOW.plus(Duration.ofDays(100)), "ACTIVE");
        UUID exactSeven = fx.insertKey("exact-7d", FIXED_NOW.minus(Duration.ofDays(20)),
                FIXED_NOW.minus(Duration.ofDays(1)), FIXED_NOW.plus(Duration.ofDays(7)), "ACTIVE");

        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalActive").value(2)).andExpect(jsonPath("$.stale").value(0))
                .andExpect(jsonPath("$.expiringSoon").value(1)).andExpect(jsonPath("$.keys.length()").value(1))
                .andExpect(jsonPath("$.keys[0].id").value(exactSeven.toString()))
                .andExpect(jsonPath("$.keys[0].risks", contains("EXPIRING_SOON")));
    }

    @Test
    @DisplayName("staleDays defaults to 90, accepts 1..365 and rejects everything else")
    void staleDaysParameter() throws Exception {
        UUID usedFortyDaysAgo = fx.insertKey("used-40d", FIXED_NOW.minus(Duration.ofDays(60)),
                FIXED_NOW.minus(Duration.ofDays(40)), FIXED_NOW.plus(Duration.ofDays(100)), "ACTIVE");

        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.staleDays").value(90)).andExpect(jsonPath("$.stale").value(0))
                .andExpect(jsonPath("$.keys.length()").value(0));

        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").param("staleDays", "30").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.staleDays").value(30))
                .andExpect(jsonPath("$.stale").value(1)).andExpect(jsonPath("$.keys.length()").value(1))
                .andExpect(jsonPath("$.keys[0].id").value(usedFortyDaysAgo.toString()))
                .andExpect(jsonPath("$.keys[0].risks", contains("STALE")));

        // The inclusive edges of the accepted range are valid values, not
        // clamp points: 1 day flags the 40-day-old use, 365 days does not.
        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").param("staleDays", "1").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.staleDays").value(1))
                .andExpect(jsonPath("$.stale").value(1)).andExpect(jsonPath("$.keys.length()").value(1));
        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").param("staleDays", "365").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.staleDays").value(365))
                .andExpect(jsonPath("$.stale").value(0)).andExpect(jsonPath("$.keys.length()").value(0));

        for (String invalid : List.of("0", "366", "-1", "abc")) {
            mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").param("staleDays", invalid).cookie(adminSession))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
    }

    @Test
    @DisplayName("only ACTIVE keys are listed and counted")
    void onlyActiveKeys() throws Exception {
        UUID active = fx.insertKey("active-stale", FIXED_NOW.minus(Duration.ofDays(10)),
                FIXED_NOW.minus(Duration.ofDays(100)), FIXED_NOW.plus(Duration.ofDays(100)), "ACTIVE");
        fx.insertKey("disabled-stale", FIXED_NOW.minus(Duration.ofDays(20)), FIXED_NOW.minus(Duration.ofDays(100)),
                FIXED_NOW.plus(Duration.ofDays(100)), "DISABLED");
        fx.insertKey("revoked-never", FIXED_NOW.minus(Duration.ofDays(30)), FIXED_NOW.minus(Duration.ofDays(1)), null,
                "REVOKED");
        fx.insertKey("rotating-stale", FIXED_NOW.minus(Duration.ofDays(40)), FIXED_NOW.minus(Duration.ofDays(100)),
                FIXED_NOW.plus(Duration.ofDays(100)), "ROTATING");

        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalActive").value(1)).andExpect(jsonPath("$.neverExpires").value(0))
                .andExpect(jsonPath("$.stale").value(1)).andExpect(jsonPath("$.expiringSoon").value(0))
                .andExpect(jsonPath("$.keys.length()").value(1))
                .andExpect(jsonPath("$.keys[0].id").value(active.toString()))
                .andExpect(jsonPath("$.keys[0].risks", contains("STALE")));
    }

    @Test
    @DisplayName("the response carries no key material of any kind")
    void neverReturnsKeyMaterial() throws Exception {
        fx.insertKey("metadata-only", FIXED_NOW.minus(Duration.ofDays(10)), null, null, "ACTIVE");

        MvcResult result = mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").cookie(adminSession))
                .andExpect(status().isOk()).andReturn();
        JsonNode key = objectMapper.readTree(result.getResponse().getContentAsString()).path("keys").get(0);
        Set<String> fields = new TreeSet<>();
        key.propertyNames().forEach(name -> fields.add(name));

        assertThat(fields).containsExactlyInAnyOrder("id", "name", "userId", "username", "projectId", "projectName",
                "purpose", "createdAt", "lastUsedAt", "expiresAt", "risks");
        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("secretDigest", "displayPrefix", "publicKeyId", "lastFour", "mk_leakchk_pre",
                "Zq9X");
    }

    @Test
    @DisplayName("regular users are forbidden and anonymous requests are unauthorized")
    void permissionBoundary() throws Exception {
        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk").cookie(userSession)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/v1/admin/virtual-keys/risk")).andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Cookie cookie(MvcResult result, String name) {
        if (result.getResponse().getCookies() == null) {
            return null;
        }
        for (Cookie cookie : result.getResponse().getCookies()) {
            if (name.equals(cookie.getName())) {
                return cookie;
            }
        }
        return null;
    }

    private final class Fixture {
        final UUID tenantId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        final UUID providerId = UUID.randomUUID();
        final UUID productId = UUID.randomUUID();
        final UUID subscriptionId = UUID.randomUUID();
        final UUID credentialId = UUID.randomUUID();
        final UUID projectId = UUID.randomUUID();
        final UUID grantId = UUID.randomUUID();
        final UUID ownerId = UUID.randomUUID();

        void reset() {
            for (String table : List.of("usage_event", "cache_hit_event", "cache_entry", "request_usage_records",
                    "price_snapshot", "virtual_key_models", "key_project_binding", "model_approval", "virtual_keys",
                    "project_provider_grant_models", "project_provider_grants", "unattributed_policy",
                    "upstream_credential_versions", "upstream_credentials", "plan_seats", "upstream_subscriptions",
                    "project_memberships", "project_repositories", "projects", "provider_products", "providers",
                    "admin_audit_events", "team_memberships", "teams", "user_sessions", "users")) {
                try {
                    jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
                } catch (Exception ignored) {
                    // Child-first order above covers the canonical FK set.
                }
            }
        }

        void insertOwner(String password) {
            jdbc.update("""
                    INSERT INTO users (id, tenant_id, username, display_name, password_hash, role, status,
                                       must_change_password, version)
                    VALUES (:id, :tenantId, 'key_owner', 'Key Owner', :hash, 'USER', 'ACTIVE', FALSE, 0)
                    """, new MapSqlParameterSource("id", ownerId).addValue("tenantId", tenantId).addValue("hash",
                    passwordHasher.hash(password)));
        }

        void insertCatalogAndGrant() {
            jdbc.update("""
                    INSERT INTO providers (id, slug, display_name, status, version)
                    VALUES (:id, 'test-provider', 'Test Provider', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", providerId));
            jdbc.update("""
                    INSERT INTO provider_products
                        (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                         supported_wire_protocols, base_url_templates, auth_scheme, implementation_status,
                         balance_authority, version)
                    VALUES (:productId, :providerId, 'test-product', 'Test Product', 'PAYG', 'SINGLE_SHARED',
                            '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}',
                            'VERIFIED', 'OFFICIAL_API', 0)
                    """, new MapSqlParameterSource("productId", productId).addValue("providerId", providerId));
            jdbc.update("""
                    INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                    VALUES (:projectId, :tenantId, 'P1', 'Project One', 'ACTIVE', 'core-ai', 0)
                    """, new MapSqlParameterSource("projectId", projectId).addValue("tenantId", tenantId));
            jdbc.update("""
                    INSERT INTO upstream_subscriptions
                        (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                    VALUES (:id, :tenantId, :productId, 'Sub', 'PAYG', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", subscriptionId).addValue("tenantId", tenantId)
                    .addValue("productId", productId));
            jdbc.update("""
                    INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                    VALUES (:id, :tenantId, :subscriptionId, 'Cred', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", credentialId).addValue("tenantId", tenantId)
                    .addValue("subscriptionId", subscriptionId));
            jdbc.update("""
                    INSERT INTO project_provider_grants
                        (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by,
                         version)
                    VALUES (:grantId, :tenantId, :projectId, :productId, :credentialId, 'ACTIVE',
                            '00000000-0000-0000-0000-000000000000', 0)
                    """,
                    new MapSqlParameterSource("grantId", grantId).addValue("tenantId", tenantId)
                            .addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", credentialId));
        }

        UUID insertKey(String name, Instant createdAt, Instant lastUsedAt, Instant expiresAt, String status) {
            UUID keyId = UUID.randomUUID();
            MapSqlParameterSource params = new MapSqlParameterSource("keyId", keyId).addValue("tenantId", tenantId)
                    .addValue("publicKeyId", "pk-" + keyId).addValue("userId", ownerId).addValue("projectId", projectId)
                    .addValue("grantId", grantId).addValue("credentialId", credentialId).addValue("name", name)
                    .addValue("status", status).addValue("createdAt", Timestamp.from(createdAt))
                    .addValue("lastUsedAt", lastUsedAt == null ? null : Timestamp.from(lastUsedAt), Types.TIMESTAMP)
                    .addValue("expiresAt", expiresAt == null ? null : Timestamp.from(expiresAt), Types.TIMESTAMP);
            jdbc.update("""
                    INSERT INTO virtual_keys
                        (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id, project_id,
                         grant_id, upstream_credential_id, purpose, name, cache_policy, status, created_at,
                         last_used_at, expires_at, version)
                    VALUES (:keyId, :tenantId, :publicKeyId, decode('c0ffee', 'hex'), 'mk_leakchk_pre', 'Zq9X',
                            :userId, :projectId, :grantId, :credentialId, 'CLAUDE_CODE', :name, 'DISABLED', :status,
                            :createdAt, :lastUsedAt, :expiresAt, 0)
                    """, params);
            return keyId;
        }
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
