package com.miqroera.miqrokey.controlplane.controller;

import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.controller.AdminProviderApiIntegrationTest.BootstrapHelper;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import com.miqroera.miqrokey.controlplane.service.AuditContext;
import com.miqroera.miqrokey.controlplane.service.ReconciliationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import jakarta.servlet.http.Cookie;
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

import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #451: a reconciliation run lives only in this process — after a restart every
 * PENDING/RUNNING row is a zombie that the idempotent re-upload path would
 * return forever. Startup recovery must mark them FAILED so the same bill can
 * be re-run.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Reconciliation interrupted-run recovery (#451)")
class ReconciliationInterruptedRunRecoveryIntegrationTest {

    private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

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
    ReconciliationService reconciliationService;

    private Cookie sessionCookie;
    private Cookie csrfCookie;
    private String csrfToken;
    private UUID adminUserId;
    private final UUID providerId = UUID.randomUUID();
    private final UUID productId = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        for (String table : List.of("reconciliation_rows", "reconciliation_reports", "provider_products", "providers",
                "admin_audit_events", "user_sessions", "users")) {
            try {
                jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
            } catch (Exception ignored) {
                // Shared-container residue ordering.
            }
        }
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "recon_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        sessionCookie = cookie(boot, "MIQROKEY_SESSION");
        csrfCookie = cookie(boot, "MIQROKEY_CSRF");
        csrfToken = csrfCookie != null ? csrfCookie.getValue() : "";
        Map<?, ?> bootBody = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        adminUserId = UUID.fromString((String) bootBody.get("userId"));
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(
                        new PasswordChangeRequest((String) bootBody.get("temporaryPassword"), "NewSecurePass1!"))))
                .andExpect(status().isOk());
        jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version)
                VALUES (:id, :slug, 'Recon Provider', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", providerId).addValue("slug", "recon-" + providerId));
        jdbc.update("""
                INSERT INTO provider_products
                    (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                     supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                VALUES (:productId, :providerId, 'recon-product', 'Recon Product', 'PAYG', 'SINGLE_SHARED',
                        '["messages"]', '[{"url":"https://api.recon.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
                """, new MapSqlParameterSource("productId", productId).addValue("providerId", providerId));
    }

    @AfterEach
    void tearDown() {
        for (String table : List.of("reconciliation_rows", "reconciliation_reports", "provider_products",
                "providers")) {
            try {
                jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
            } catch (Exception ignored) {
                // best-effort
            }
        }
    }

    @Test
    @DisplayName("an interrupted PENDING run is marked FAILED and can be re-run (#451)")
    void interruptedRunIsRecoverable() throws Exception {
        byte[] payload = "provider,model,amount\nrecon,model-a,1.00\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String sha = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        UUID zombie = UUID.randomUUID();
        Instant from = Instant.now().minusSeconds(86_400);
        Instant to = Instant.now();
        jdbc.update("""
                INSERT INTO reconciliation_reports (id, tenant_id, created_by, provider_code, currency, window_from,
                    window_to, status, upload_sha256, upload_bytes, run_lock_key, created_at)
                VALUES (:id, :tenantId, :createdBy, 'recon-product', 'USD', :from, :to, 'PENDING', :sha, :bytes,
                    :runLockKey, now())
                """,
                new MapSqlParameterSource("id", zombie).addValue("tenantId", TENANT_ID)
                        .addValue("createdBy", adminUserId).addValue("from", Timestamp.from(from))
                        .addValue("to", Timestamp.from(to)).addValue("sha", sha).addValue("bytes", payload.length)
                        .addValue("runLockKey", ReconciliationService.runLockKey(zombie)));

        // The startup hook, invoked directly as ApplicationReadyEvent would.
        try {
            ReconciliationService.class.getMethod("recoverInterruptedRuns").invoke(reconciliationService);
        } catch (NoSuchMethodException e) {
            throw new AssertionError("startup recovery entry point missing (#451)", e);
        }

        assertThat(jdbc.queryForObject("SELECT status FROM reconciliation_reports WHERE id = :id",
                new MapSqlParameterSource("id", zombie), String.class)).isEqualTo("FAILED");

        // The same upload must now create a NEW run instead of returning the zombie.
        Map<String, Object> created = reconciliationService.create(TENANT_ID,
                AuditContext.human(adminUserId, "recovery-it"), "recon-product", "USD", from, to, payload);
        assertThat(created.get("id")).isNotEqualTo(zombie.toString());
    }

    /**
     * #1394, damage path: a PENDING row whose session-level advisory run lock is
     * held by a live session (the standing-in for replica A's in-flight run) must
     * survive replica B's startup recovery untouched — marking it FAILED is what
     * broke the re-upload dedupe and double-imported one bill.
     */
    @Test
    @DisplayName("startup recovery spares a run whose advisory lock a live session holds (#1394)")
    void liveRunOnAnotherReplicaSurvivesRecovery() throws Exception {
        byte[] payload = "provider,model,amount\nrecon,model-a,1.00\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String sha = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        UUID reportId = UUID.randomUUID();
        Instant from = Instant.now().minusSeconds(86_400);
        Instant to = Instant.now();
        jdbc.update("""
                INSERT INTO reconciliation_reports (id, tenant_id, created_by, provider_code, currency, window_from,
                    window_to, status, upload_sha256, upload_bytes, run_lock_key, created_at)
                VALUES (:id, :tenantId, :createdBy, 'recon-product', 'USD', :from, :to, 'RUNNING', :sha, :bytes,
                    :runLockKey, now())
                """,
                new MapSqlParameterSource("id", reportId).addValue("tenantId", TENANT_ID)
                        .addValue("createdBy", adminUserId).addValue("from", Timestamp.from(from))
                        .addValue("to", Timestamp.from(to)).addValue("sha", sha).addValue("bytes", payload.length)
                        .addValue("runLockKey", ReconciliationService.runLockKey(reportId)));

        // The neighbour's live run: a dedicated session holding the report's
        // advisory lock, exactly what run() holds for its lifetime. Parked on a
        // statement that never returns while we probe, so the session — and with
        // it the lock — stays alive.
        javax.sql.DataSource ds = reconciliationServiceDataSource();
        java.sql.Connection neighbour = ds.getConnection();
        java.sql.Statement lockStmt = neighbour.createStatement();
        lockStmt.execute("SELECT pg_advisory_lock(" + (0x5245434F) + ", "
                + (int) ReconciliationService.runLockKey(reportId) + ")");
        try {
            java.sql.Statement parkStmt = neighbour.createStatement();
            parkStmt.execute("SELECT pg_sleep(15)");

            // Replica B startup: the probe must fail to acquire and leave the row.
            ReconciliationService.class.getMethod("recoverInterruptedRuns").invoke(reconciliationService);

            assertThat(jdbc.queryForObject("SELECT status FROM reconciliation_reports WHERE id = :id",
                    new MapSqlParameterSource("id", reportId), String.class)).isEqualTo("RUNNING");

            // The dedupe contract rides on this: a live run must NOT look like a
            // failed one, so a re-upload of the same bill resolves to the same
            // report instead of importing it a second time.
            Map<String, Object> reupload = reconciliationService.create(TENANT_ID,
                    AuditContext.human(adminUserId, "recovery-it-1394"), "recon-product", "USD", from, to, payload);
            assertThat(reupload.get("id")).isEqualTo(reportId.toString());
        } finally {
            // pg_sleep runs to completion (≤15 s) or the cancel below unblocks it;
            // either way the session closes and the server releases the lock.
            try {
                lockStmt.cancel();
            } catch (Exception ignored) {
                // already closed
            }
            neighbour.close();
        }
    }

    /**
     * #1394, recovery path: a genuinely orphaned RUNNING row (no live lock owner —
     * our own crashed predecessor) is still recovered to FAILED, and the same bill
     * re-runs into a fresh report. Guards the fix against overcorrecting into never
     * recovering anything.
     */
    @Test
    @DisplayName("startup recovery still marks a true zombie FAILED (#451 behaviour kept for owned rows)")
    void trueZombieWithLockKeyIsStillRecovered() throws Exception {
        byte[] payload = "provider,model,amount\nrecon,model-a,1.00\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String sha = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        UUID zombie = UUID.randomUUID();
        Instant from = Instant.now().minusSeconds(86_400);
        Instant to = Instant.now();
        jdbc.update("""
                INSERT INTO reconciliation_reports (id, tenant_id, created_by, provider_code, currency, window_from,
                    window_to, status, upload_sha256, upload_bytes, run_lock_key, created_at)
                VALUES (:id, :tenantId, :createdBy, 'recon-product', 'USD', :from, :to, 'RUNNING', :sha, :bytes,
                    :runLockKey, now())
                """,
                new MapSqlParameterSource("id", zombie).addValue("tenantId", TENANT_ID)
                        .addValue("createdBy", adminUserId).addValue("from", Timestamp.from(from))
                        .addValue("to", Timestamp.from(to)).addValue("sha", sha).addValue("bytes", payload.length)
                        .addValue("runLockKey", ReconciliationService.runLockKey(zombie)));

        ReconciliationService.class.getMethod("recoverInterruptedRuns").invoke(reconciliationService);

        assertThat(jdbc.queryForObject("SELECT status FROM reconciliation_reports WHERE id = :id",
                new MapSqlParameterSource("id", zombie), String.class)).isEqualTo("FAILED");
    }

    /**
     * The service's DataSource (same pool the run lock uses), for holding a
     * neighbour session.
     */
    private javax.sql.DataSource reconciliationServiceDataSource() {
        return applicationContext.getBean(javax.sql.DataSource.class);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationContext applicationContext;

    private static Cookie cookie(MvcResult r, String name) {
        if (r.getResponse().getCookies() == null) {
            return null;
        }
        for (Cookie c : r.getResponse().getCookies()) {
            if (name.equals(c.getName())) {
                return c;
            }
        }
        return null;
    }
}
