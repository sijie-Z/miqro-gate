package com.miqroera.miqrokey.controlplane.controller;

import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
 * End-to-end Virtual Key lifecycle on PostgreSQL: create through the management
 * API, digest-only persistence, key-project binding, model snapshot, rotation
 * grace in the gateway route snapshot, and revoke.
 *
 * <p>
 * Verifies the closed loop: API create → DB rows → route snapshot loader sees
 * the new key with its binding, credential, and models.
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Virtual Key API integration tests (PostgreSQL)")
class MeVirtualKeyApiIntegrationTest {

    static final String TAG = "core-ai";
    static final String MODEL_A = "claude-3-7-sonnet";
    static final String MODEL_B = "claude-3-5-haiku";

    static {
        AbstractControlPlaneIntegrationTest.POSTGRES.getJdbcUrl();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
        registry.add("miqrokey.bootstrap-secret-file", () -> BootstrapHelper.secretFile().toAbsolutePath().toString());
        // 5-minute rotation grace so the ROTATING key stays routable in tests.
        registry.add("miqrokey.virtual-key-rotate-grace", () -> "PT5M");
        registry.add("miqrokey.gateway-base-url", () -> "https://gateway.test.internal");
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
        MvcResult boot = bootstrapAdmin();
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

    // ------------------------------------------------------------------
    // create
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create returns one-time secret and persists digest-only with binding and models")
    void createFullFlow() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        MvcResult r = postJson("/api/v1/me/virtual-keys",
                Map.of("name", "claude-code-main", "projectId", fx.projectId, "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE", "allowedModels", List.of(MODEL_A)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.shownOnce").value(true))
                .andExpect(jsonPath("$.baseUrl").value("https://gateway.test.internal")).andReturn();

        Map<?, ?> body = objectMapper.readValue(r.getResponse().getContentAsString(), Map.class);
        String secret = (String) body.get("secret");
        String id = (String) body.get("id");
        assertThat(secret).startsWith("mqk_live_").endsWith("." + TAG);

        // DB: digest only — the 32-byte HMAC digest is stored, and no column
        // that could carry plaintext material contains the secret string.
        String digestHex = jdbc.queryForObject("SELECT encode(secret_digest, 'hex') FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", UUID.fromString(id)), String.class);
        assertThat(digestHex).hasSize(64);
        Integer plaintextLeaks = jdbc.queryForObject("""
                SELECT COUNT(*) FROM virtual_keys WHERE id = :id AND (
                    public_key_id LIKE '%' || :secret || '%'
                 OR display_prefix LIKE '%' || :secret || '%'
                 OR last_four LIKE '%' || :secret || '%')
                """, new MapSqlParameterSource("id", UUID.fromString(id)).addValue("secret", secret), Integer.class);
        assertThat(plaintextLeaks).isZero();

        // Binding is ACTIVE and points at the project.
        String boundProject = jdbc.queryForObject(
                "SELECT project_id FROM key_project_binding WHERE virtual_key_id = :id AND status = 'ACTIVE'",
                new MapSqlParameterSource("id", UUID.fromString(id)), String.class);
        assertThat(boundProject).isEqualTo(fx.projectId.toString());

        // Model authorization snapshot.
        List<String> models = jdbc.query(
                "SELECT model_id FROM virtual_key_models WHERE virtual_key_id = :id ORDER BY model_id",
                new MapSqlParameterSource("id", UUID.fromString(id)), (rs, i) -> rs.getString(1));
        assertThat(models).containsExactly(MODEL_A);

        // Route snapshot picks up the new key end to end.
        RouteSnapshot snapshot = snapshot();
        assertThat(snapshot.keys()).containsKey(secretPublicKeyId(secret));
        RouteSnapshot.BindingRecord binding = snapshot.binding(UUID.fromString(id), TAG);
        assertThat(binding).isNotNull();
        assertThat(binding.projectTag()).isEqualTo(TAG);
        assertThat(snapshot.credentials()).containsKey(fx.credentialId);
        assertThat(snapshot.credentials().get(fx.credentialId).baseUrl()).isEqualTo("https://api.test.example");
        assertThat(snapshot.models(UUID.fromString(id))).containsExactly(MODEL_A);

        // GET list/detail expose safe metadata, never the secret.
        mockMvc.perform(get("/api/v1/me/virtual-keys").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].display").isNotEmpty()).andExpect(jsonPath("$[0].projectTag").value(TAG));
        mockMvc.perform(get("/api/v1/me/virtual-keys/" + id).cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.cachePolicy").value("DISABLED"));
    }

    @Test
    @DisplayName("create without project routing tag is rejected")
    void createRejectsMissingProjectTag() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(null);

        postJson("/api/v1/me/virtual-keys",
                Map.of("name", "k", "projectId", fx.projectId, "providerProductId", fx.productId, "credentialGrantId",
                        fx.grantId, "purpose", "CLAUDE_CODE"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ROUTING_TAG_MISSING"))
                .andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("路由标签")));
    }

    @Test
    @DisplayName("create with a model outside the grant is rejected")
    void createRejectsModelNotGranted() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        postJson("/api/v1/me/virtual-keys",
                Map.of("name", "k", "projectId", fx.projectId, "providerProductId", fx.productId, "credentialGrantId",
                        fx.grantId, "purpose", "CLAUDE_CODE", "allowedModels", List.of("gpt-4")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MODEL_NOT_GRANTED"));
    }

    @Test
    @DisplayName("create without allowedModels defaults to all granted models")
    void createDefaultsToAllGrantedModels() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        MvcResult r = postJson("/api/v1/me/virtual-keys", Map.of("name", "k", "projectId", fx.projectId,
                "providerProductId", fx.productId, "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE"))
                .andExpect(status().isCreated()).andReturn();

        Map<?, ?> body = objectMapper.readValue(r.getResponse().getContentAsString(), Map.class);
        List<String> models = jdbc.query(
                "SELECT model_id FROM virtual_key_models WHERE virtual_key_id = :id ORDER BY model_id",
                new MapSqlParameterSource("id", UUID.fromString((String) body.get("id"))), (rs, i) -> rs.getString(1));
        assertThat(models).containsExactlyInAnyOrder(MODEL_A, MODEL_B);
    }

    // ------------------------------------------------------------------
    // rotate
    // ------------------------------------------------------------------

    @Test
    @DisplayName("rotate keeps old key routable during grace and routes the replacement")
    void rotateGraceWindow() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);

        MvcResult r = postJson("/api/v1/me/virtual-keys/" + keyId + "/rotate", Map.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.shownOnce").value(true)).andReturn();
        Map<?, ?> body = objectMapper.readValue(r.getResponse().getContentAsString(), Map.class);
        UUID newKeyId = UUID.fromString((String) body.get("id"));

        // Old key: ROTATING with a future revoked_at and replaced_by set.
        MapSqlParameterSource oldP = new MapSqlParameterSource("id", keyId);
        assertThat(jdbc.queryForObject("SELECT status FROM virtual_keys WHERE id = :id", oldP, String.class))
                .isEqualTo("ROTATING");
        assertThat(jdbc.queryForObject("SELECT replaced_by_key_id FROM virtual_keys WHERE id = :id", oldP, UUID.class))
                .isEqualTo(newKeyId);
        assertThat(
                jdbc.queryForObject("SELECT revoked_at > now() FROM virtual_keys WHERE id = :id", oldP, Boolean.class))
                .isTrue();

        // Route snapshot still routes BOTH keys while the old one is in grace.
        RouteSnapshot snapshot = snapshot();
        assertThat(snapshot.keys().values()).extracting(RouteSnapshot.KeyRecord::publicKeyId)
                .contains(fx.publicKeyId(keyId), fx.publicKeyId(newKeyId));

        // Expire the grace window: the old key drops out of the snapshot.
        jdbc.update("UPDATE virtual_keys SET revoked_at = now() - interval '1 minute' WHERE id = :id", oldP);
        RouteSnapshot after = snapshot();
        assertThat(after.keys().values()).extracting(RouteSnapshot.KeyRecord::publicKeyId)
                .doesNotContain(fx.publicKeyId(keyId)).contains(fx.publicKeyId(newKeyId));
    }

    @Test
    @DisplayName("rotate rejects a revoked key")
    void rotateRejectsRevokedKey() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);
        postJson("/api/v1/me/virtual-keys/" + keyId + "/revoke", Map.of()).andExpect(status().isOk());

        postJson("/api/v1/me/virtual-keys/" + keyId + "/rotate", Map.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("KEY_NOT_ROTATABLE"));
    }

    // ------------------------------------------------------------------
    // revoke
    // ------------------------------------------------------------------

    @Test
    @DisplayName("revoke drops the key from the route snapshot immediately")
    void revokeDropsFromSnapshot() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);

        postJson("/api/v1/me/virtual-keys/" + keyId + "/revoke", Map.of()).andExpect(status().isOk());

        MapSqlParameterSource p = new MapSqlParameterSource("id", keyId);
        assertThat(jdbc.queryForObject("SELECT status FROM virtual_keys WHERE id = :id", p, String.class))
                .isEqualTo("REVOKED");
        assertThat(
                jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM virtual_keys WHERE id = :id", p, Boolean.class))
                .isTrue();

        RouteSnapshot snapshot = snapshot();
        assertThat(snapshot.keys().values()).extracting(RouteSnapshot.KeyRecord::publicKeyId)
                .doesNotContain(fx.publicKeyId(keyId));

        // Second revoke is a conflict.
        postJson("/api/v1/me/virtual-keys/" + keyId + "/revoke", Map.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("KEY_NOT_REVOCABLE"));
    }

    // ------------------------------------------------------------------
    // disable / enable / rename (#582)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("disable drops the key from the route snapshot; enable restores it intact")
    void disableAndEnableRoundTrip() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);

        postJson("/api/v1/me/virtual-keys/" + keyId + "/disable", Map.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"));
        assertThat(jdbc.queryForObject("SELECT status FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), String.class)).isEqualTo("DISABLED");

        // The snapshot drops the disabled key: downstream this is the uniform
        // unknown-key 404 (anti-enumeration), and bindings/models survive.
        RouteSnapshot snapshot = snapshot();
        assertThat(snapshot.keys().values()).extracting(RouteSnapshot.KeyRecord::publicKeyId)
                .doesNotContain(fx.publicKeyId(keyId));
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM key_project_binding WHERE virtual_key_id = :id AND status = 'ACTIVE'",
                new MapSqlParameterSource("id", keyId), Integer.class)).isEqualTo(1);

        // Double disable is a conflict; enable restores routing.
        postJson("/api/v1/me/virtual-keys/" + keyId + "/disable", Map.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("KEY_NOT_DISABLEABLE"));
        postJson("/api/v1/me/virtual-keys/" + keyId + "/enable", Map.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        RouteSnapshot restored = snapshot();
        assertThat(restored.keys()).containsKey(fx.publicKeyId(keyId));
        assertThat(restored.binding(keyId, TAG)).isNotNull();

        postJson("/api/v1/me/virtual-keys/" + keyId + "/enable", Map.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("KEY_NOT_ENABLEABLE"));
    }

    @Test
    @DisplayName("disable is rejected for a ROTATING key")
    void disableRejectsRotatingKey() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);
        postJson("/api/v1/me/virtual-keys/" + keyId + "/rotate", Map.of()).andExpect(status().isOk());

        postJson("/api/v1/me/virtual-keys/" + keyId + "/disable", Map.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("KEY_NOT_DISABLEABLE"));
    }

    @Test
    @DisplayName("rename updates the name, audits from/to, and keeps the key routable")
    void renameFlows() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);

        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of("name", "renamed-key")).andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("renamed-key"));
        assertThat(jdbc.queryForObject("SELECT name FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), String.class)).isEqualTo("renamed-key");
        // Audited with both endpoints; routing does not depend on the name.
        String summary = jdbc.queryForObject(
                "SELECT change_summary::text FROM admin_audit_events WHERE action = 'VIRTUAL_KEY_RENAME' "
                        + "AND target_id = :id",
                new MapSqlParameterSource("id", keyId), String.class);
        assertThat(summary).contains("claude-code-main").contains("renamed-key");
        assertThat(snapshot().keys()).containsKey(fx.publicKeyId(keyId));

        // Blank names are rejected by bean validation.
        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of("name", "  ")).andExpect(status().isBadRequest());

        // Revoked tombstones cannot be renamed.
        postJson("/api/v1/me/virtual-keys/" + keyId + "/revoke", Map.of()).andExpect(status().isOk());
        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of("name", "too-late")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("KEY_NOT_RENAMEABLE"));
    }

    /**
     * #1152 (residue): the rename used to write the whole entity back, including
     * {@code last_used_at}. Reads build that field as
     * {@code COALESCE(virtual_keys.last_used_at, MAX(usage_event.occurred_at))}, so
     * the rename froze the derived maximum into the column: after any later usage
     * the list endpoint kept reporting the moment of the rename. Same failure mode
     * as the rest of the family — the call succeeded, the response looked right,
     * and a column the caller never touched moved.
     */
    @Test
    @DisplayName("rename does not freeze the derived last-used timestamp (#1152)")
    void renameDoesNotFreezeLastUsed() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);

        // One usage event an hour ago: the read mirrors it while the column is NULL.
        Instant usedAt = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, provider_request_id, virtual_key_id, project_id,
                    provider_product_id, credential_id, model_id, cache_level, input_tokens, output_tokens,
                    total_tokens, latency_ms, upstream_status_code, is_complete, usage_missing,
                    gateway_request_id, occurred_at)
                VALUES (:id, :tenantId, 'ren-req', :keyId, :projectId, :productId, :credentialId, 'claude-3-7-sonnet',
                        'UPSTREAM', 1, 1, 2, 10, 200, TRUE, FALSE, 'ren-greq', :occurredAt)
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", fx.tenantId)
                .addValue("keyId", keyId).addValue("projectId", fx.projectId).addValue("productId", fx.productId)
                .addValue("credentialId", fx.credentialId).addValue("occurredAt", java.sql.Timestamp.from(usedAt)));

        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of("name", "renamed-after-use")).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT last_used_at FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), java.sql.Timestamp.class))
                .as("the derived value is not frozen into the physical column").isNull();

        // A later usage event must still move what the API reports.
        Instant later = usedAt.plus(30, ChronoUnit.MINUTES);
        jdbc.update("UPDATE usage_event SET occurred_at = :ts WHERE virtual_key_id = :id",
                new MapSqlParameterSource("ts", java.sql.Timestamp.from(later)).addValue("id", keyId));
        mockMvc.perform(get("/api/v1/me/virtual-keys").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].lastUsedAt").value(later.toString()));
    }

    /**
     * #1382 (same family): {@code VirtualKeyService} built its change summary with
     * a private {@code escapeJson} that handled {@code \}, {@code "} and the three
     * short escapes but left every OTHER control character raw. A JSON body may
     * carry a form-feed escape, which Jackson decodes to a real U+000C control
     * character; nothing in the request validation rejects it, and {@code sanitize}
     * only rewrites quotes and line breaks — so the raw byte reached the
     * {@code ::jsonb} cast in {@code AuditServiceImpl.record}. The create then
     * threw and rolled back instead of creating the key, i.e. a key name decided
     * whether the audited action happened at all.
     *
     * <p>
     * The control character is built with {@code (char) 0x0C} rather than written
     * as a backslash-u source escape: the lexer expands those before parsing, which
     * would put a raw control byte in this file.
     * </p>
     */
    @Test
    @DisplayName("a control character in the key name does not break the audit summary (#1382)")
    void controlCharacterInNameIsAudited() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        String name = "ctrl" + (char) 0x0C + "name";
        MvcResult created = postJson("/api/v1/me/virtual-keys",
                Map.of("name", name, "projectId", fx.projectId, "providerProductId", fx.productId, "credentialGrantId",
                        fx.grantId, "purpose", "CLAUDE_CODE", "allowedModels", List.of(MODEL_A)))
                .andExpect(status().isCreated()).andReturn();
        UUID keyId = UUID.fromString(
                (String) objectMapper.readValue(created.getResponse().getContentAsString(), Map.class).get("id"));

        assertThat(jdbc.queryForObject("SELECT name FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), String.class))
                .as("the name is stored verbatim, control character included").isEqualTo(name);

        // Read back through ::text and parse it: the summary must be a JSON
        // document that round-trips the name, not a splice that happens to hold the
        // right bytes.
        String summary = jdbc.queryForObject(
                "SELECT change_summary::text FROM admin_audit_events WHERE action = 'VIRTUAL_KEY_CREATE' "
                        + "AND target_id = :id",
                new MapSqlParameterSource("id", keyId), String.class);
        Map<?, ?> parsed = objectMapper.readValue(summary, Map.class);
        assertThat(parsed.get("name")).as("the audited name is the decoded value").isEqualTo(name);
        assertThat(parsed.get("purpose")).isEqualTo("CLAUDE_CODE");
    }

    @Test
    @DisplayName("disable/rename on an unknown key is a uniform 404")
    void disableAndRenameUnknownKeyAre404() throws Exception {
        UUID unknown = UUID.randomUUID();
        postJson("/api/v1/me/virtual-keys/" + unknown + "/disable", Map.of()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("KEY_NOT_FOUND"));
        patchJson("/api/v1/me/virtual-keys/" + unknown, Map.of("name", "x")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("KEY_NOT_FOUND"));
    }

    // ------------------------------------------------------------------
    // grants endpoint
    // ------------------------------------------------------------------

    @Test
    @DisplayName("grants endpoint lists project with tag and granted models")
    void grantsEndpoint() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        mockMvc.perform(get("/api/v1/me/grants").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.projects[0].projectTag").value(TAG))
                .andExpect(jsonPath("$.projects[0].id").value(fx.projectId.toString()))
                // Models are served in lexicographic order (deterministic API).
                .andExpect(jsonPath("$.grants[0].models[0]").value(MODEL_B))
                .andExpect(jsonPath("$.grants[0].models[1]").value(MODEL_A))
                .andExpect(jsonPath("$.purposes[0]").isNotEmpty());
    }

    @Test
    @DisplayName("#1145: the unattributed bucket is not offered as a bindable project")
    void grantsEndpointOmitsUnattributedBucket() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        fx.insertSystemProject();

        // What feeds the key-creation picker has to agree with what creation accepts:
        // requireBindableProject rejects a system project (#647), so listing it here
        // offers a choice that can only come back 400 PROJECT_NOT_SELECTABLE. An admin
        // sees every ACTIVE project, so the endpoint serves it with no grant at all —
        // the fixture above has none. (The dropdown narrows this list to the projects a
        // grant covers, so the option became *visible* once an admin granted the
        // bucket;
        // the response was wrong either way.)
        mockMvc.perform(get("/api/v1/me/grants").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.projects.length()").value(1))
                .andExpect(jsonPath("$.projects[0].id").value(fx.projectId.toString()));
    }

    @Test
    @DisplayName("停用账号后，其 Virtual Key 立即退出路由快照（不再花公司的钱）")
    void disablingTheOwnerRemovesTheirKeysFromTheSnapshot() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);
        String publicKeyId = jdbc.queryForObject("SELECT public_key_id FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), String.class);
        UUID ownerId = jdbc.queryForObject("SELECT user_id FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), UUID.class);

        assertThat(snapshot().keys()).containsKey(publicKeyId);

        // Disabling an account revokes portal sessions; the Virtual Key is what
        // actually spends money, so it must stop routing as well. The snapshot only
        // carries keys whose owner is ACTIVE.
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE id = :id", new MapSqlParameterSource("id", ownerId));

        assertThat(snapshot().keys()).doesNotContainKey(publicKeyId);
    }

    // ------------------------------------------------------------------
    // ADR-0023: per-key request-side cache breakpoint injection
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create accepts cacheInjectionPolicy, persists it, echoes it and audits it")
    void createWithCacheInjectionPolicy() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        MvcResult r = postJson("/api/v1/me/virtual-keys",
                Map.of("name", "inject-main", "projectId", fx.projectId, "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE", "allowedModels", List.of(MODEL_A),
                        "cacheInjectionPolicy", "BREAKPOINTS"))
                .andExpect(status().isCreated()).andReturn();
        UUID keyId = UUID
                .fromString((String) objectMapper.readValue(r.getResponse().getContentAsString(), Map.class).get("id"));

        assertThat(jdbc.queryForObject("SELECT cache_injection_policy FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), String.class)).isEqualTo("BREAKPOINTS");
        mockMvc.perform(get("/api/v1/me/virtual-keys").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].cacheInjectionPolicy").value("BREAKPOINTS"));
        String summary = jdbc.queryForObject(
                "SELECT change_summary::text FROM admin_audit_events WHERE action = 'VIRTUAL_KEY_CREATE' "
                        + "AND target_id = :id",
                new MapSqlParameterSource("id", keyId), String.class);
        assertThat(summary).contains("cacheInjectionPolicy").contains("BREAKPOINTS");
    }

    @Test
    @DisplayName("PATCH toggles cacheInjectionPolicy, audits it and refreshes the gateway snapshot")
    void updateCacheInjectionPolicy() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);
        String publicKeyId = jdbc.queryForObject("SELECT public_key_id FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), String.class);
        assertThat(snapshot().key(publicKeyId).cacheInjectionPolicy()).isEqualTo("OFF");

        patchJson("/api/v1/me/virtual-keys/" + keyId,
                Map.of("name", "claude-code-main", "cacheInjectionPolicy", "BREAKPOINTS")).andExpect(status().isOk())
                .andExpect(jsonPath("$.cacheInjectionPolicy").value("BREAKPOINTS"))
                .andExpect(jsonPath("$.name").value("claude-code-main"));
        assertThat(snapshot().key(publicKeyId).cacheInjectionPolicy()).isEqualTo("BREAKPOINTS");
        String summary = jdbc.queryForObject(
                "SELECT change_summary::text FROM admin_audit_events "
                        + "WHERE action = 'VIRTUAL_KEY_CACHE_INJECTION_CHANGE' AND target_id = :id",
                new MapSqlParameterSource("id", keyId), String.class);
        assertThat(summary).contains("OFF").contains("BREAKPOINTS");

        // The pre-ADR-0023 rename body keeps working and preserves the switch.
        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of("name", "renamed-key")).andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("renamed-key"))
                .andExpect(jsonPath("$.cacheInjectionPolicy").value("BREAKPOINTS"));

        // The switch flips back off in the same request that renames the key.
        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of("name", "renamed-key", "cacheInjectionPolicy", "OFF"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cacheInjectionPolicy").value("OFF"));
        assertThat(snapshot().key(publicKeyId).cacheInjectionPolicy()).isEqualTo("OFF");
    }

    @Test
    @DisplayName("an invalid policy value is rejected; a revoked key cannot be updated")
    void updateCacheInjectionPolicyValidation() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKey(TAG);

        patchJson("/api/v1/me/virtual-keys/" + keyId,
                Map.of("name", "claude-code-main", "cacheInjectionPolicy", "ENABLED"))
                .andExpect(status().isBadRequest());
        // `name` stays required, exactly as before ADR-0023.
        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of()).andExpect(status().isBadRequest());

        postJson("/api/v1/me/virtual-keys/" + keyId + "/revoke", Map.of()).andExpect(status().isOk());
        patchJson("/api/v1/me/virtual-keys/" + keyId, Map.of("name", "too-late", "cacheInjectionPolicy", "BREAKPOINTS"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("KEY_NOT_RENAMEABLE"));
    }

    @Test
    @DisplayName("rotation preserves the cache-injection policy")
    void rotationPreservesCacheInjectionPolicy() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        UUID keyId = createKeyWithPolicy(TAG, "BREAKPOINTS");

        MvcResult rotated = postJson("/api/v1/me/virtual-keys/" + keyId + "/rotate", Map.of())
                .andExpect(status().isOk()).andReturn();
        UUID newKeyId = UUID.fromString(
                (String) objectMapper.readValue(rotated.getResponse().getContentAsString(), Map.class).get("id"));
        String newPublicKeyId = jdbc.queryForObject("SELECT public_key_id FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", newKeyId), String.class);

        assertThat(jdbc.queryForObject("SELECT cache_injection_policy FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", newKeyId), String.class)).isEqualTo("BREAKPOINTS");
        assertThat(snapshot().key(newPublicKeyId).cacheInjectionPolicy()).isEqualTo("BREAKPOINTS");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private MvcResult bootstrapAdmin() throws Exception {
        return mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "adm_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
    }

    private UUID createKey(String tag) throws Exception {
        return createKeyWithPolicy(tag, null);
    }

    private UUID createKeyWithPolicy(String tag, String cacheInjectionPolicy) throws Exception {
        Map<String, Object> payload = new java.util.HashMap<>(
                Map.of("name", "claude-code-main", "projectId", fx.projectId, "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE", "allowedModels", List.of(MODEL_A)));
        if (cacheInjectionPolicy != null) {
            payload.put("cacheInjectionPolicy", cacheInjectionPolicy);
        }
        MvcResult r = postJson("/api/v1/me/virtual-keys", payload).andExpect(status().isCreated()).andReturn();
        Map<?, ?> body = objectMapper.readValue(r.getResponse().getContentAsString(), Map.class);
        return UUID.fromString((String) body.get("id"));
    }

    private ResultActions postJson(String path, Object payload) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken).content(objectMapper.writeValueAsString(payload)));
    }

    private ResultActions patchJson(String path, Object payload) throws Exception {
        return mockMvc.perform(patch(path).contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                .header("X-CSRF-Token", csrfToken).content(objectMapper.writeValueAsString(payload)));
    }

    private RouteSnapshot snapshot() {
        return new JdbcRouteSnapshotLoader(jdbc, objectMapper).load(1L, Instant.now());
    }

    private static Cookie cookie(MvcResult r, String name) {
        if (r.getResponse().getCookies() == null)
            return null;
        for (Cookie c : r.getResponse().getCookies())
            if (name.equals(c.getName()))
                return c;
        return null;
    }

    /**
     * Extracts the public key ID from a full display string
     * ({@code mqk_live_<22ch pkId>_<43ch secret>.<tag>}). The pkId length is fixed,
     * so substring extraction is safe even though the secret's base64url alphabet
     * contains underscores.
     */
    private static String secretPublicKeyId(String secret) {
        return secret.substring("mqk_live_".length(), "mqk_live_".length() + 22);
    }

    /** Direct JDBC fixtures: catalog, project, grant, credential. */
    // ------------------------------------------------------------------
    // ADR-0018: single key, multiple projects
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create with projectIds binds one key to several projects (ADR-0018)")
    void createBindsMultipleProjects() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        fx.insertSecondProjectWithGrant("qa-tag", "P2");

        MvcResult r = postJson("/api/v1/me/virtual-keys",
                Map.of("name", "multi-project-key", "projectId", fx.projectId, "projectIds",
                        List.of(fx.projectId, fx.secondProjectId), "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.boundProjects.length()").value(2)).andReturn();
        String keyId = (String) objectMapper.readValue(r.getResponse().getContentAsString(), Map.class).get("id");

        // Both bindings persisted, each with its own grant.
        Integer bindings = jdbc.queryForObject(
                "SELECT count(*) FROM key_project_binding WHERE virtual_key_id = :id AND status = 'ACTIVE'",
                new MapSqlParameterSource("id", UUID.fromString(keyId)), Integer.class);
        assertThat(bindings).isEqualTo(2);

        // The route snapshot exposes one binding per (key, tag): the presented
        // label selects the project, credential, product and granted models.
        RouteSnapshot snapshot = snapshot();
        RouteSnapshot.BindingRecord primary = snapshot.binding(UUID.fromString(keyId), TAG);
        RouteSnapshot.BindingRecord secondary = snapshot.binding(UUID.fromString(keyId), "qa-tag");
        assertThat(primary).isNotNull();
        assertThat(secondary).isNotNull();
        assertThat(primary.projectId()).isEqualTo(fx.projectId);
        assertThat(secondary.projectId()).isEqualTo(fx.secondProjectId);
        assertThat(secondary.credentialId()).isEqualTo(fx.secondCredentialId);
        assertThat(secondary.grantId()).isEqualTo(fx.secondGrantId);
        // An unbound label resolves to nothing (uniform invalid-key path).
        assertThat(snapshot.binding(UUID.fromString(keyId), "someone-elses-tag")).isNull();
    }

    @Test
    @DisplayName("an additional project without a matching grant is refused (ADR-0018)")
    void additionalProjectWithoutGrantIsRefused() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        fx.insertSecondProjectWithoutGrant("qa-tag", "P2");

        postJson("/api/v1/me/virtual-keys",
                Map.of("name", "multi-project-key", "projectId", fx.projectId, "projectIds",
                        List.of(fx.projectId, fx.secondProjectId), "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROJECT_GRANT_MISSING"));
    }

    @Test
    @DisplayName("rotation mirrors every project binding (ADR-0018)")
    void rotateMirrorsAllBindings() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);
        fx.insertSecondProjectWithGrant("qa-tag", "P2");

        MvcResult created = postJson("/api/v1/me/virtual-keys",
                Map.of("name", "multi-project-key", "projectId", fx.projectId, "projectIds",
                        List.of(fx.projectId, fx.secondProjectId), "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE"))
                .andExpect(status().isCreated()).andReturn();
        String keyId = (String) objectMapper.readValue(created.getResponse().getContentAsString(), Map.class).get("id");

        MvcResult rotated = postJson("/api/v1/me/virtual-keys/" + keyId + "/rotate", Map.of())
                .andExpect(status().isOk()).andReturn();
        String newKeyId = (String) objectMapper.readValue(rotated.getResponse().getContentAsString(), Map.class)
                .get("id");

        RouteSnapshot snapshot = snapshot();
        assertThat(snapshot.binding(UUID.fromString(newKeyId), TAG)).isNotNull();
        assertThat(snapshot.binding(UUID.fromString(newKeyId), "qa-tag")).isNotNull();
    }

    @Test
    @DisplayName("create accepts POLICY_EXACT_WITH_TOOLS and exposes it in API and route snapshot (#1583)")
    void createAcceptsPolicyExactWithTools() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        MvcResult created = postJson("/api/v1/me/virtual-keys",
                Map.of("name", "agent-cache-main", "projectId", fx.projectId, "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE", "allowedModels", List.of(MODEL_A),
                        "cachePolicy", "POLICY_EXACT_WITH_TOOLS"))
                .andExpect(status().isCreated()).andReturn();

        Map<?, ?> body = objectMapper.readValue(created.getResponse().getContentAsString(), Map.class);
        UUID keyId = UUID.fromString((String) body.get("id"));
        String secret = (String) body.get("secret");

        assertThat(jdbc.queryForObject("SELECT cache_policy FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), String.class)).isEqualTo("POLICY_EXACT_WITH_TOOLS");

        mockMvc.perform(get("/api/v1/me/virtual-keys/" + keyId).cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.cachePolicy").value("POLICY_EXACT_WITH_TOOLS"));

        assertThat(snapshot().key(secretPublicKeyId(secret)).cachePolicy()).isEqualTo("POLICY_EXACT_WITH_TOOLS");
    }

    @Test
    @DisplayName("create rejects unsupported cachePolicy values with 400 (#1583)")
    void createRejectsInvalidCachePolicy() throws Exception {
        fx.insertProviderCatalog();
        fx.insertProjectWithGrant(TAG);

        postJson("/api/v1/me/virtual-keys",
                Map.of("name", "agent-cache-bad", "projectId", fx.projectId, "providerProductId", fx.productId,
                        "credentialGrantId", fx.grantId, "purpose", "CLAUDE_CODE", "allowedModels", List.of(MODEL_A),
                        "cachePolicy", "BOGUS"))
                .andExpect(status().isBadRequest());
    }

    private final class Fixture {
        final UUID tenantId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        final UUID providerId = UUID.randomUUID();
        final UUID productId = UUID.randomUUID();
        final UUID subscriptionId = UUID.randomUUID();
        final UUID credentialId = UUID.randomUUID();
        final UUID projectId = UUID.randomUUID();
        final UUID grantId = UUID.randomUUID();
        final UUID adminId = UUID.randomUUID();
        final UUID secondProjectId = UUID.randomUUID();
        final UUID secondSubscriptionId = UUID.randomUUID();
        final UUID secondCredentialId = UUID.randomUUID();
        final UUID secondGrantId = UUID.randomUUID();
        final UUID systemProjectId = UUID.randomUUID();

        void reset() {
            // Child-first FK order: virtual keys reference grants, credentials,
            // projects and users; grants reference credentials; etc.
            for (String table : List.of("virtual_key_models", "key_project_binding", "model_approval", "virtual_keys",
                    "project_provider_grant_models", "project_provider_grants", "unattributed_policy",
                    "upstream_credential_versions", "upstream_credentials", "plan_seats", "upstream_subscriptions",
                    "project_memberships", "project_repositories", "projects", "provider_products", "providers",
                    "admin_audit_events", "user_sessions", "users")) {
                try {
                    jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
                } catch (Exception ignored) {
                    // Tolerate migration variance; FK violations are caught by the
                    // ordering above in the canonical migration set.
                }
            }
        }

        void insertProviderCatalog() {
            MapSqlParameterSource p = new MapSqlParameterSource();
            p.addValue("providerId", providerId).addValue("productId", productId);
            jdbc.update("""
                    INSERT INTO providers (id, slug, display_name, status, version)
                    VALUES (:providerId, 'test-provider', 'Test Provider', 'ACTIVE', 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO provider_products
                        (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                         supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                    VALUES (:productId, :providerId, 'test-product', 'Test Product', 'PAYG', 'SINGLE_SHARED',
                            '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
                    """, p);
        }

        void insertProjectWithGrant(String tag) {
            MapSqlParameterSource p = new MapSqlParameterSource();
            p.addValue("tenantId", tenantId).addValue("projectId", projectId).addValue("subscriptionId", subscriptionId)
                    .addValue("credentialId", credentialId).addValue("grantId", grantId)
                    .addValue("productId", productId).addValue("tag", tag);
            jdbc.update("""
                    INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                    VALUES (:projectId, :tenantId, 'P1', 'Project One', 'ACTIVE', :tag, 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO upstream_subscriptions
                        (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                    VALUES (:subscriptionId, :tenantId, :productId, 'Sub', 'PAYG', 'ACTIVE', 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                    VALUES (:credentialId, :tenantId, :subscriptionId, 'Cred', 'ACTIVE', 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO project_provider_grants
                        (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by,
                         version)
                    VALUES (:grantId, :tenantId, :projectId, :productId, :credentialId, 'ACTIVE', :adminId, 0)
                    """, p.addValue("adminId", adminId));
            for (String model : List.of(MODEL_A, MODEL_B)) {
                jdbc.update("""
                        INSERT INTO project_provider_grant_models (tenant_id, grant_id, model_id)
                        VALUES (:tenantId, :grantId, :model)
                        """, new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", grantId)
                        .addValue("model", model));
            }
        }

        /**
         * The UNATTRIBUTED bucket shape the policy service creates (#647): ACTIVE, no
         * routing tag, {@code system = true}. An admin's project options come from
         * every ACTIVE project in the tenant, so this one needs no grant to show up.
         */
        void insertSystemProject() {
            jdbc.update("""
                    INSERT INTO projects (id, tenant_id, code, name, description, status, project_tag, system, version)
                    VALUES (:id, :tenantId, 'UNATTRIBUTED', '未归属（系统）', 'CAA 未归属桶', 'ACTIVE', NULL, TRUE, 0)
                    """, new MapSqlParameterSource("id", systemProjectId).addValue("tenantId", tenantId));
        }

        void insertSecondProjectWithGrant(String tag, String code) {
            insertSecondProject(tag, code, true);
        }

        void insertSecondProjectWithoutGrant(String tag, String code) {
            insertSecondProject(tag, code, false);
        }

        private void insertSecondProject(String tag, String code, boolean withGrant) {
            MapSqlParameterSource p = new MapSqlParameterSource();
            p.addValue("tenantId", tenantId).addValue("projectId", secondProjectId)
                    .addValue("subscriptionId", secondSubscriptionId).addValue("credentialId", secondCredentialId)
                    .addValue("grantId", secondGrantId).addValue("productId", productId).addValue("tag", tag)
                    .addValue("code", code).addValue("adminId", adminId);
            jdbc.update("""
                    INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                    VALUES (:projectId, :tenantId, :code, 'Project Two', 'ACTIVE', :tag, 0)
                    """, p);
            if (!withGrant) {
                return;
            }
            jdbc.update("""
                    INSERT INTO upstream_subscriptions
                        (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                    VALUES (:subscriptionId, :tenantId, :productId, 'Sub2', 'PAYG', 'ACTIVE', 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                    VALUES (:credentialId, :tenantId, :subscriptionId, 'Cred2', 'ACTIVE', 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO project_provider_grants
                        (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by,
                         version)
                    VALUES (:grantId, :tenantId, :projectId, :productId, :credentialId, 'ACTIVE', :adminId, 0)
                    """, p);
            for (String model : List.of(MODEL_A, MODEL_B)) {
                jdbc.update("""
                        INSERT INTO project_provider_grant_models (tenant_id, grant_id, model_id)
                        VALUES (:tenantId, :grantId, :model)
                        """, new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", secondGrantId)
                        .addValue("model", model));
            }
        }

        String publicKeyId(UUID keyId) {
            return jdbc.queryForObject("SELECT public_key_id FROM virtual_keys WHERE id = :id",
                    new MapSqlParameterSource("id", keyId), String.class);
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
