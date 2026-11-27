package com.miqroera.miqrokey.controlplane.controller;

import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.controller.AdminProviderApiIntegrationTest.BootstrapHelper;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.ExportTaskView;
import com.miqroera.miqrokey.controlplane.service.AuditContext;
import com.miqroera.miqrokey.controlplane.service.ExportTaskService;
import com.miqroera.miqrokey.domain.usage.ExportFormat;
import com.miqroera.miqrokey.domain.usage.ExportStatus;
import com.miqroera.miqrokey.domain.usage.ExportTask;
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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Orphaned export tasks: rendering runs on the control plane's own executor, so
 * a restart between the PENDING insert and the final update leaves the row
 * "in progress" forever. These tests pin the reclaim path — only old unfinished
 * rows are touched, the sweep is idempotent, and a render that finishes after
 * the sweep cannot resurrect the reclaimed row as SUCCEEDED.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Stale export sweep integration tests (PostgreSQL)")
class ExportStaleSweepIntegrationTest {

    private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final Duration THRESHOLD = Duration.ofMinutes(30);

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
    ExportTaskService exportTaskService;
    @Autowired
    DataSource dataSource;

    private UUID adminId;

    @BeforeEach
    void setUp() throws Exception {
        resetDb();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "stale_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        Map<?, ?> body = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        adminId = UUID.fromString((String) body.get("userId"));
    }

    @AfterEach
    void tearDown() {
        resetDb();
    }

    @Test
    @DisplayName("stale PENDING and RUNNING tasks become FAILED; fresh and finished rows are untouched")
    void sweepsOnlyStaleUnfinishedTasks() {
        UUID stalePending = seedExport("PENDING", Instant.now().minus(2, ChronoUnit.HOURS));
        UUID staleRunning = seedExport("RUNNING", Instant.now().minus(2, ChronoUnit.HOURS));
        UUID freshPending = seedExport("PENDING", Instant.now());
        UUID finished = seedExport("SUCCEEDED", Instant.now().minus(2, ChronoUnit.HOURS));

        int reclaimed = exportTaskService.sweepStale(THRESHOLD);

        assertThat(reclaimed).as("stale PENDING + stale RUNNING").isEqualTo(2);
        assertThat(statusOf(stalePending)).isEqualTo("FAILED");
        assertThat(errorOf(stalePending)).isNotBlank().contains("重新发起导出");
        assertThat(finishedAtOf(stalePending)).as("finished_at is stamped by the sweep").isNotNull();
        assertThat(statusOf(staleRunning)).isEqualTo("FAILED");
        assertThat(errorOf(staleRunning)).isNotBlank();
        assertThat(statusOf(freshPending)).as("a living task is not reaped").isEqualTo("PENDING");
        assertThat(errorOf(freshPending)).isNull();
        assertThat(finishedAtOf(freshPending)).isNull();
        assertThat(statusOf(finished)).as("finished artifacts are not the stale sweep's business").isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("a second sweep reclaims nothing and leaves the first reclaim untouched")
    void sweepIsIdempotent() {
        UUID stale = seedExport("PENDING", Instant.now().minus(2, ChronoUnit.HOURS));

        assertThat(exportTaskService.sweepStale(THRESHOLD)).isEqualTo(1);
        Instant firstFinishedAt = finishedAtOf(stale);
        String firstError = errorOf(stale);
        assertThat(firstFinishedAt).isNotNull();

        assertThat(exportTaskService.sweepStale(THRESHOLD)).as("second sweep updates zero rows").isZero();

        assertThat(statusOf(stale)).isEqualTo("FAILED");
        assertThat(finishedAtOf(stale)).isEqualTo(firstFinishedAt);
        assertThat(errorOf(stale)).isEqualTo(firstError);
    }

    /**
     * The real race, not a copy of the SQL: create a task, hold its renderer at
     * its first read of {@code usage_event}, sweep it while it is RUNNING, then
     * let the render finish. Its final SUCCEEDED update must match zero rows
     * because the row is no longer RUNNING.
     */
    @Test
    @DisplayName("a render that finishes after the sweep cannot turn the reclaimed row SUCCEEDED")
    void lateRenderCannotResurrectReclaimedTask() throws Exception {
        Connection lock = dataSource.getConnection();
        UUID taskId;
        try {
            lock.setAutoCommit(false);
            try (Statement statement = lock.createStatement()) {
                // Fail fast instead of hanging if another transaction holds the table.
                statement.execute("SET LOCAL lock_timeout = '10s'");
                statement.execute("LOCK TABLE usage_event IN ACCESS EXCLUSIVE MODE");
            }
            ExportTask task = exportTaskService.create(TENANT_ID, adminId, ExportFormat.CSV,
                    Instant.now().minus(1, ChronoUnit.HOURS), Instant.now(),
                    AuditContext.human(adminId, "req-stale-race"));
            taskId = task.id();

            // RUNNING is stamped before the renderer touches usage_event; with the
            // table locked it can go no further until the sweep has happened.
            awaitStatus(taskId, "RUNNING", Duration.ofSeconds(15));

            assertThat(exportTaskService.sweepStale(Duration.ZERO)).isEqualTo(1);
            assertThat(statusOf(taskId)).isEqualTo("FAILED");
        } finally {
            lock.rollback();
            lock.close();
        }

        awaitRenderFinished(Duration.ofSeconds(15));

        assertThat(statusOf(taskId)).as("late renderer must not overwrite the reclaim").isEqualTo("FAILED");
        assertThat(errorOf(taskId)).contains("重新发起导出");
        assertThat(shaOf(taskId)).as("no artifact fields from the late renderer").isNull();
        assertThat(fileBytesOf(taskId)).isNull();
        assertThat(rowCountOf(taskId)).isNull();
        // The row stays visible (and explains itself) rather than being stuck or hidden.
        ExportTaskView visible = exportTaskService.taskMeta(TENANT_ID, taskId);
        assertThat(visible.status()).isEqualTo(ExportStatus.FAILED);
        assertThat(visible.errorMessage()).isNotBlank();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private UUID seedExport(String status, Instant createdAt) {
        return seedExport(status, createdAt, null);
    }

    private UUID seedExport(String status, Instant createdAt, Instant finishedAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO export_tasks (id, tenant_id, created_by, format, period_from, period_to, status,
                    created_at, finished_at)
                VALUES (:id, :tenantId, :createdBy, 'CSV', :from, :to, :status, :createdAt, :finishedAt)
                """,
                new MapSqlParameterSource("id", id).addValue("tenantId", TENANT_ID).addValue("createdBy", adminId)
                        .addValue("from", java.sql.Timestamp.from(Instant.now().minus(30, ChronoUnit.DAYS)))
                        .addValue("to", java.sql.Timestamp.from(Instant.now().minus(29, ChronoUnit.DAYS)))
                        .addValue("status", status).addValue("createdAt", java.sql.Timestamp.from(createdAt))
                        .addValue("finishedAt",
                                finishedAt != null ? java.sql.Timestamp.from(finishedAt) : null));
        return id;
    }

    private void awaitStatus(UUID id, String expected, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        String last = null;
        while (Instant.now().isBefore(deadline)) {
            last = statusOf(id);
            if (expected.equals(last)) {
                return;
            }
            Thread.sleep(20);
        }
        fail("task %s never reached %s (last status: %s)", id, expected, last);
    }

    /** Waits until no worker thread is executing ExportTaskService.run. */
    private void awaitRenderFinished(Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            boolean rendering = Thread.getAllStackTraces().entrySet().stream()
                    .filter(entry -> "usage-export".equals(entry.getKey().getName()))
                    .flatMap(entry -> Arrays.stream(entry.getValue()))
                    .anyMatch(frame -> ExportTaskService.class.getName().equals(frame.getClassName())
                            && "run".equals(frame.getMethodName()));
            if (!rendering) {
                return;
            }
            Thread.sleep(10);
        }
        fail("export renderer did not finish within %s", timeout);
    }

    private String statusOf(UUID id) {
        return jdbc.queryForObject("SELECT status FROM export_tasks WHERE id = :id",
                new MapSqlParameterSource("id", id), String.class);
    }

    private String errorOf(UUID id) {
        return jdbc.queryForObject("SELECT error_message FROM export_tasks WHERE id = :id",
                new MapSqlParameterSource("id", id), String.class);
    }

    private Instant finishedAtOf(UUID id) {
        return jdbc.queryForObject("SELECT finished_at FROM export_tasks WHERE id = :id",
                new MapSqlParameterSource("id", id),
                (rs, rowNum) -> rs.getTimestamp(1) != null ? rs.getTimestamp(1).toInstant() : null);
    }

    private String shaOf(UUID id) {
        return jdbc.queryForObject("SELECT sha256 FROM export_tasks WHERE id = :id", new MapSqlParameterSource("id", id),
                String.class);
    }

    private byte[] fileBytesOf(UUID id) {
        return jdbc.queryForObject("SELECT file_bytes FROM export_tasks WHERE id = :id",
                new MapSqlParameterSource("id", id), (rs, rowNum) -> rs.getBytes(1));
    }

    private Long rowCountOf(UUID id) {
        return jdbc.queryForObject("SELECT row_count FROM export_tasks WHERE id = :id",
                new MapSqlParameterSource("id", id), (rs, rowNum) -> rs.getObject(1, Long.class));
    }

    private void resetDb() {
        for (String table : List.of("export_tasks", "admin_audit_events", "user_sessions", "users")) {
            try {
                jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
            } catch (Exception ignored) {
                // Child-first order above covers the canonical FK set.
            }
        }
    }
}
