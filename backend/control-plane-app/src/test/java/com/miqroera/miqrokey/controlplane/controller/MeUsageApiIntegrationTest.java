package com.miqroera.miqrokey.controlplane.controller;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import jakarta.servlet.http.Cookie;
import org.assertj.core.api.Assertions;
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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Usage statistics endpoints against real PostgreSQL: summary aggregation with
 * cost from price snapshots, paged records, and strict caller scoping (only the
 * user's own keys count).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Usage API integration tests (PostgreSQL)")
class MeUsageApiIntegrationTest {

    static final String MODEL = "claude-3-7-sonnet";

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

    private Cookie sessionCookie;
    private Cookie csrfCookie;
    private String csrfToken;
    private final Fixture fx = new Fixture();

    @BeforeEach
    void setUp() throws Exception {
        fx.reset();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "adm_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        sessionCookie = cookie(boot, "MIQROKEY_SESSION");
        csrfCookie = cookie(boot, "MIQROKEY_CSRF");
        csrfToken = csrfCookie != null ? csrfCookie.getValue() : "";
        // Bootstrap admin is created with mustChangePassword=true; SessionFilter
        // 401s every path outside the password-change allowlist until the temp
        // password is rotated. Clear the gate so /me/** is reachable.
        Map<?, ?> bootBody = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        String tempPassword = (String) bootBody.get("temporaryPassword");
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(new PasswordChangeRequest(tempPassword, "NewSecurePass1!"))))
                .andExpect(status().isOk());
    }

    @AfterEach
    void tearDown() {
        fx.reset();
    }

    @Test
    @DisplayName("summary aggregates only the caller's own keys with cost from price snapshots")
    void summaryScopedToOwnKeys() throws Exception {
        fx.insertCatalogAndGrant();
        UUID keyId = fx.createOwnKey();
        fx.insertOtherUsersKey();
        fx.insertPrices();
        fx.insertUsage(keyId, "chatcmpl-own-1", 1_000L, 500L);
        // A cache hit (coalesced) request: counted in requests.coalesced, its
        // tokens still feed input/output (aggregator charges them to
        // gatewayObserved, never upstreamPaid).
        fx.insertUsage(keyId, null, 200L, 100L, "COALESCED");
        // Other user's usage must be invisible to the caller.
        fx.insertUsage(fx.otherKeyId, "chatcmpl-other-1", 9_000L, 9_000L);

        mockMvc.perform(get("/api/v1/me/usage/summary").param("groupBy", "VIRTUAL_KEY").cookie(sessionCookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groupBy").value("virtual_key"))
                .andExpect(jsonPath("$.groups").isArray()).andExpect(jsonPath("$.groups.length()").value(1))
                // upstream + coalesced = 2 requests, 1,200 input / 600 output tokens
                .andExpect(jsonPath("$.groups[0].requests.upstream").value(1))
                .andExpect(jsonPath("$.groups[0].requests.coalesced").value(1))
                .andExpect(jsonPath("$.groups[0].tokens.input").value(1_200))
                .andExpect(jsonPath("$.groups[0].tokens.output").value(600))
                // input 1200 * 1.00/1e6 = 0.0012; output 600 * 2.00/1e6 = 0.0012
                .andExpect(jsonPath("$.groups[0].cost.gatewayObserved").value(0.0024))
                .andExpect(jsonPath("$.groups[0].cost.upstreamPaid").value(0.002))
                // totals are the serialized record components; Requests.total() is a
                // derived method and is NOT part of the JSON (assert components).
                .andExpect(jsonPath("$.totals.requests.upstream").value(1))
                .andExpect(jsonPath("$.totals.requests.coalesced").value(1));
    }

    @Test
    @DisplayName("summary with no keys returns a zeroed summary")
    void summaryWithNoKeys() throws Exception {
        mockMvc.perform(get("/api/v1/me/usage/summary").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.groupBy").value("project")).andExpect(jsonPath("$.groups.length()").value(0))
                .andExpect(jsonPath("$.totals.requests.upstream").value(0))
                .andExpect(jsonPath("$.totals.cost.upstreamPaid").value(0));
    }

    @Test
    @DisplayName("records pages the caller's own usage, newest first")
    void recordsPaged() throws Exception {
        fx.insertCatalogAndGrant();
        UUID keyId = fx.createOwnKey();
        fx.insertPrices();
        fx.insertUsage(keyId, "chatcmpl-own-1", 1_000L, 500L);
        fx.insertUsage(keyId, "chatcmpl-own-2", 200L, 100L);

        mockMvc.perform(get("/api/v1/me/usage/records").param("page", "1").param("size", "1").cookie(sessionCookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.size").value(1))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].providerRequestId").value("chatcmpl-own-2"))
                .andExpect(jsonPath("$.items[0].inputTokens").value(200))
                .andExpect(jsonPath("$.items[0].outputTokens").value(100))
                .andExpect(jsonPath("$.items[0].modelId").value(MODEL));

        mockMvc.perform(get("/api/v1/me/usage/records").param("page", "2").param("size", "1").cookie(sessionCookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].providerRequestId").value("chatcmpl-own-1"))
                .andExpect(jsonPath("$.items[0].latencyMs").value(42))
                .andExpect(jsonPath("$.items[0].upstreamStatusCode").value(200))
                .andExpect(jsonPath("$.items[0].isComplete").value(true))
                .andExpect(jsonPath("$.items[0].usageMissing").value(false));
    }

    @Test
    @DisplayName("#1128/#1139: the self-service records carry the same attribution fields (incl. candidates) as the admin ones")
    void recordsCarryAttribution() throws Exception {
        fx.insertCatalogAndGrant();
        UUID keyId = fx.createOwnKey();
        fx.insertPrices();
        // Distinct instants: the ordering asserted below must not rest on a tie between
        // two rows inserted in the same second.
        fx.insertAttributedUsage(keyId, "chatcmpl-attr", 10L, 5L, Instant.now().minusSeconds(120), "RESOLVED_SUFFIX", 1,
                "git_remote", "MEDIUM");
        // Fresh row (the me-side fixture timestamps it at now), so it sorts above the
        // attributed one without relying on a tie-break.
        fx.insertUsage(keyId, "chatcmpl-plain", 10L, 5L);

        MvcResult r = mockMvc.perform(get("/api/v1/me/usage/records").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2)).andReturn();
        JsonNode items = objectMapper.readTree(r.getResponse().getContentAsString()).path("items");
        JsonNode plain = items.get(0); // newest first
        JsonNode attributed = items.get(1);

        // The self-service mapper is a second, separately written mapper — a swap there
        // is invisible to the admin test, so it has to be asserted here too.
        Assertions.assertThat(attributed.path("resolutionStatus").asText()).isEqualTo("RESOLVED_SUFFIX");
        // #1139: 1 candidate = the suffix merely matched the only binding — the same
        // "no decision" fact SOLE_BINDING records; the count is what tells them apart.
        Assertions.assertThat(attributed.path("resolutionCandidates").asInt()).isEqualTo(1);
        Assertions.assertThat(attributed.path("claimSource").asText()).isEqualTo("git_remote");
        Assertions.assertThat(attributed.path("claimConfidence").asText()).isEqualTo("MEDIUM");
        // Present-and-null, not absent: doesNotExist() would also accept a field the
        // API
        // stopped sending, which is a different contract.
        Assertions.assertThat(plain.path("resolutionStatus").isNull()).isTrue();
        Assertions.assertThat(plain.path("resolutionCandidates").isNull()).isTrue();
        Assertions.assertThat(plain.path("claimSource").isNull()).isTrue();
        Assertions.assertThat(plain.path("claimConfidence").isNull()).isTrue();
        // #1426: the client verdict travels with the other claim fields; absent on
        // the row that never sent the header (present-and-null, same rule).
        Assertions.assertThat(attributed.path("claimStatus").isNull()).isTrue();
        Assertions.assertThat(plain.path("claimStatus").isNull()).isTrue();
    }

    @Test
    @DisplayName("#1426: POLICY_ROUTED rows carry the client verdict — AMBIGUOUS and UNATTRIBUTED are countable separately")
    void recordsCarryClaimStatus() throws Exception {
        fx.insertCatalogAndGrant();
        UUID keyId = fx.createOwnKey();
        fx.insertPrices();
        // Two rows under the same POLICY_ROUTED ruling — only the client's verdict
        // tells 「证据打架」 from 「完全无线索」 (external review Q4).
        fx.insertAttributedUsage(keyId, "chatcmpl-amb", 10L, 5L, Instant.now().minusSeconds(180), "POLICY_ROUTED", 2,
                null, "LOW", "AMBIGUOUS");
        fx.insertAttributedUsage(keyId, "chatcmpl-una", 10L, 5L, Instant.now().minusSeconds(120), "POLICY_ROUTED", 2,
                null, "NONE", "UNATTRIBUTED");

        MvcResult r = mockMvc.perform(get("/api/v1/me/usage/records").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2)).andReturn();
        JsonNode items = objectMapper.readTree(r.getResponse().getContentAsString()).path("items");

        Assertions.assertThat(items.get(0).path("resolutionStatus").asText()).isEqualTo("POLICY_ROUTED");
        Assertions.assertThat(items.get(0).path("claimStatus").asText()).isEqualTo("UNATTRIBUTED");
        Assertions.assertThat(items.get(1).path("resolutionStatus").asText()).isEqualTo("POLICY_ROUTED");
        Assertions.assertThat(items.get(1).path("claimStatus").asText()).isEqualTo("AMBIGUOUS");

        // The Q4 countability, stated the way the audit will state it: the two
        // buckets are separate rows in SQL, on the column the gateway persists.
        Integer ambiguous = jdbc.queryForObject(
                """
                        SELECT count(*) FROM usage_event WHERE resolution_status = 'POLICY_ROUTED' AND claim_status = 'AMBIGUOUS'
                        """,
                new MapSqlParameterSource(), Integer.class);
        Integer unattributed = jdbc.queryForObject(
                """
                        SELECT count(*) FROM usage_event WHERE resolution_status = 'POLICY_ROUTED' AND claim_status = 'UNATTRIBUTED'
                        """,
                new MapSqlParameterSource(), Integer.class);
        Assertions.assertThat(ambiguous).isEqualTo(1);
        Assertions.assertThat(unattributed).isEqualTo(1);
    }

    @Test
    @DisplayName("records reject invalid pagination and oversized windows")
    void recordsValidation() throws Exception {
        mockMvc.perform(get("/api/v1/me/usage/records").param("page", "0").cookie(sessionCookie))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PAGE_INVALID"));
        mockMvc.perform(get("/api/v1/me/usage/records").param("size", "999").cookie(sessionCookie))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SIZE_INVALID"));
        mockMvc.perform(get("/api/v1/me/usage/summary").param("groupBy", "bogus").cookie(sessionCookie))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("GROUP_BY_INVALID"));
        mockMvc.perform(get("/api/v1/me/usage/records").param("from", "2026-01-01T00:00:00Z")
                .param("to", "2026-12-31T00:00:00Z").cookie(sessionCookie)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TIME_RANGE_TOO_WIDE"));
    }

    @Test
    @DisplayName("#1200: the self-service cache_level dimension is served (the console's cache-level dropdown)")
    void myUsageCacheLevelGroupingIsServed() throws Exception {
        fx.insertCatalogAndGrant();
        UUID keyId = fx.createOwnKey();
        fx.insertPrices();
        // The exact request the front-end's 缓存级别 dropdown sends (lower-case
        // value): one L1 hit on a 1000/500 response, one L2 hit on a 2000/1000
        // one. Before #1200 this was a 500 INTERNAL_ERROR.
        fx.insertCacheHits(keyId, 1_000L, 500L, 1, 0);
        fx.insertCacheHits(keyId, 2_000L, 1_000L, 0, 1);

        MvcResult r = mockMvc
                .perform(get("/api/v1/me/usage/summary").param("groupBy", "cache_level").cookie(sessionCookie))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groupBy").value("cache_level"))
                .andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[*].label", containsInAnyOrder("L1_HIT", "L2_HIT")))
                .andExpect(jsonPath("$.groups[?(@.label=='L1_HIT')].requests.l1Hit").value(contains(1)))
                .andExpect(jsonPath("$.groups[?(@.label=='L1_HIT')].requests.l2Hit").value(contains(0)))
                .andExpect(jsonPath("$.groups[?(@.label=='L2_HIT')].requests.l1Hit").value(contains(0)))
                .andExpect(jsonPath("$.groups[?(@.label=='L2_HIT')].requests.l2Hit").value(contains(1))).andReturn();
        JsonNode groups = objectMapper.readTree(r.getResponse().getContentAsString()).path("groups");
        Assertions.assertThat(savedByGatewayCache(groups, "L1_HIT")).isEqualByComparingTo("0.002");
        Assertions.assertThat(savedByGatewayCache(groups, "L2_HIT")).isEqualByComparingTo("0.004");
    }

    /**
     * The cache-saving figure of the group with {@code label}, exact-comparable.
     */
    private static BigDecimal savedByGatewayCache(JsonNode groups, String label) {
        for (JsonNode group : groups) {
            if (label.equals(group.path("label").asText())) {
                return group.path("cost").path("savedByGatewayCache").decimalValue();
            }
        }
        throw new AssertionError("no group labelled " + label + " in " + groups);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Cookie cookie(MvcResult r, String name) {
        if (r.getResponse().getCookies() == null)
            return null;
        for (Cookie c : r.getResponse().getCookies())
            if (name.equals(c.getName()))
                return c;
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
        final UUID otherUserId = UUID.randomUUID();
        final UUID otherKeyId = UUID.randomUUID();

        void reset() {
            for (String table : List.of("usage_event", "cache_hit_event", "cache_entry", "price_snapshot",
                    "virtual_key_models", "key_project_binding", "model_approval", "virtual_keys",
                    "project_provider_grant_models", "project_provider_grants", "unattributed_policy",
                    "upstream_credential_versions", "upstream_credentials", "plan_seats", "upstream_subscriptions",
                    "project_memberships", "project_repositories", "projects", "provider_products", "providers",
                    "admin_audit_events", "user_sessions", "users")) {
                try {
                    jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
                } catch (Exception ignored) {
                    // Ordering above is child-first for the canonical migration set.
                }
            }
        }

        void insertCatalogAndGrant() throws Exception {
            jdbc.update("""
                    INSERT INTO providers (id, slug, display_name, status, version)
                    VALUES (:id, 'test-provider', 'Test Provider', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", providerId));
            jdbc.update("""
                    INSERT INTO provider_products
                        (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                         supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                    VALUES (:productId, :providerId, 'test-product', 'Test Product', 'PAYG', 'SINGLE_SHARED',
                            '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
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
            jdbc.update("""
                    INSERT INTO project_provider_grant_models (tenant_id, grant_id, model_id)
                    VALUES (:tenantId, :grantId, :model)
                    """, new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", grantId).addValue("model",
                    MODEL));
        }

        UUID createOwnKey() throws Exception {
            MvcResult r = mockMvc.perform(post("/api/v1/me/virtual-keys").contentType(MediaType.APPLICATION_JSON)
                    .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                    .content(objectMapper.writeValueAsString(Map.of("name", "k", "projectId", projectId,
                            "providerProductId", productId, "credentialGrantId", grantId, "purpose", "CLAUDE_CODE"))))
                    .andExpect(status().isCreated()).andReturn();
            Map<?, ?> body = objectMapper.readValue(r.getResponse().getContentAsString(), Map.class);
            return UUID.fromString((String) body.get("id"));
        }

        /** A key owned by another user; its usage must stay invisible to the caller. */
        void insertOtherUsersKey() {
            MapSqlParameterSource p = new MapSqlParameterSource();
            p.addValue("otherUserId", otherUserId).addValue("tenantId", tenantId).addValue("otherKeyId", otherKeyId)
                    .addValue("projectId", projectId).addValue("grantId", grantId)
                    .addValue("credentialId", credentialId);
            jdbc.update("""
                    INSERT INTO users (id, tenant_id, username, display_name, password_hash, role, status,
                                       must_change_password, version)
                    VALUES (:otherUserId, :tenantId, 'other_user', 'Other', decode('00', 'hex'), 'USER', 'ACTIVE',
                            FALSE, 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO virtual_keys
                        (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id, project_id,
                         grant_id, upstream_credential_id, purpose, name, cache_policy, status, version)
                    VALUES (:otherKeyId, :tenantId, 'pk-other', decode('00', 'hex'), 'pre', '0000', :otherUserId,
                            :projectId, :grantId, :credentialId, 'CLAUDE_CODE', 'other', 'DISABLED', 'ACTIVE', 0)
                    """, p);
        }

        void insertPrices() {
            Instant effective = Instant.parse("2026-01-01T00:00:00Z");
            jdbc.update(
                    """
                            INSERT INTO price_snapshot
                                (id, provider_product_id, model_id, price_dimension, currency, unit_price, effective_from, source,
                                 created_at)
                            VALUES (:id, :productId, :model, 'INPUT', 'USD', 1.00, :effective, 'MANUAL', now())
                            """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", productId)
                            .addValue("model", MODEL).addValue("effective", Timestamp.from(effective)));
            jdbc.update(
                    """
                            INSERT INTO price_snapshot
                                (id, provider_product_id, model_id, price_dimension, currency, unit_price, effective_from, source,
                                 created_at)
                            VALUES (:id, :productId, :model, 'OUTPUT', 'USD', 2.00, :effective, 'MANUAL', now())
                            """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", productId)
                            .addValue("model", MODEL).addValue("effective", Timestamp.from(effective)));
        }

        void insertUsage(UUID keyId, String providerRequestId, long input, long output) {
            insertUsage(keyId, providerRequestId, input, output, "UPSTREAM");
        }

        void insertUsage(UUID keyId, String providerRequestId, long input, long output, String cacheLevel) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            :cacheLevel, :input, :output, :total, 42, 200, TRUE, FALSE, 'greq', :occurredAt)
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("providerRequestId", providerRequestId).addValue("keyId", keyId)
                            .addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", credentialId).addValue("model", MODEL)
                            .addValue("cacheLevel", cacheLevel).addValue("input", input).addValue("output", output)
                            .addValue("total", input + output).addValue("occurredAt", Timestamp.from(Instant.now())));
        }

        /**
         * With the CAA attribution the gateway records for a resolved request (#1128) —
         * the self-service mapper has to carry the same fields as the admin one,
         * including the candidate cardinality (#1139) and the client verdict (#1426).
         */
        void insertAttributedUsage(UUID keyId, String providerRequestId, long input, long output, Instant occurredAt,
                String resolutionStatus, Integer resolutionCandidates, String claimSource, String claimConfidence) {
            insertAttributedUsage(keyId, providerRequestId, input, output, occurredAt, resolutionStatus,
                    resolutionCandidates, claimSource, claimConfidence, null);
        }

        /** #1426 overload carrying the client's verdict header value. */
        void insertAttributedUsage(UUID keyId, String providerRequestId, long input, long output, Instant occurredAt,
                String resolutionStatus, Integer resolutionCandidates, String claimSource, String claimConfidence,
                String claimStatus) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at,
                         resolution_status, resolution_candidates, claim_source, claim_confidence, claim_status)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            'UPSTREAM', :input, :output, :total, 42, 200, TRUE, FALSE, 'greq-attr', :occurredAt,
                            :resolutionStatus, :resolutionCandidates, :claimSource, :claimConfidence, :claimStatus)
                    """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                    .addValue("providerRequestId", providerRequestId).addValue("keyId", keyId)
                    .addValue("projectId", projectId).addValue("productId", productId)
                    .addValue("credentialId", credentialId).addValue("model", MODEL).addValue("input", input)
                    .addValue("output", output).addValue("total", input + output)
                    .addValue("occurredAt", Timestamp.from(occurredAt)).addValue("resolutionStatus", resolutionStatus)
                    .addValue("resolutionCandidates", resolutionCandidates).addValue("claimSource", claimSource)
                    .addValue("claimConfidence", claimConfidence).addValue("claimStatus", claimStatus));
        }

        /**
         * One cached response plus its hit events (#1200) — the hits half of
         * {@code groupBy=cache_level}. {@code meta_json} carries the cached response's
         * token usage, which is what each hit is valued against; the level lives on the
         * events, never on the entry.
         */
        void insertCacheHits(UUID keyId, long inputTokens, long outputTokens, int l1Hits, int l2Hits) {
            String keyHex = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "");
            String meta = "{\"usage\":{\"inputTokens\":" + inputTokens + ",\"outputTokens\":" + outputTokens + "}}";
            jdbc.update("""
                    INSERT INTO cache_entry
                        (id, tenant_id, cache_key, virtual_key_id, project_id, provider_product_id, model_id,
                         status_code, body, meta_json, hit_count_l1, hit_count_l2, created_at, updated_at)
                    VALUES (:id, :tenantId, decode(:keyHex, 'hex'), :keyId, :projectId, :productId, :model, 200,
                            decode('', 'hex'), CAST(:meta AS jsonb), :l1, :l2, now(), now())
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("keyHex", keyHex).addValue("keyId", keyId).addValue("projectId", projectId)
                            .addValue("productId", productId).addValue("model", MODEL).addValue("meta", meta)
                            .addValue("l1", l1Hits).addValue("l2", l2Hits));
            insertHitEvents(keyId, keyHex, "L1_HIT", l1Hits);
            insertHitEvents(keyId, keyHex, "L2_HIT", l2Hits);
        }

        private void insertHitEvents(UUID keyId, String keyHex, String level, int hits) {
            for (int i = 0; i < hits; i++) {
                jdbc.update("""
                        INSERT INTO cache_hit_event
                            (id, tenant_id, cache_key, virtual_key_id, project_id, provider_product_id, level,
                             occurred_at, gateway_request_id, created_at)
                        VALUES (:id, :tenantId, decode(:keyHex, 'hex'), :keyId, :projectId, :productId, :level,
                                now() - make_interval(secs => :offset), :greq, now())
                        """,
                        new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                                .addValue("keyHex", keyHex).addValue("keyId", keyId).addValue("projectId", projectId)
                                .addValue("productId", productId).addValue("level", level).addValue("offset", 2 + i)
                                .addValue("greq", UUID.randomUUID().toString()));
            }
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
