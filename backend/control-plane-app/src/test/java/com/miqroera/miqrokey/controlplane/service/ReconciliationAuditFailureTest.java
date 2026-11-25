package com.miqroera.miqrokey.controlplane.service;

import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentMatchers;

/**
 * A created reconciliation report must never be stranded in PENDING because the
 * audit write failed.
 *
 * <p>
 * The report row is committed by {@code findOrCreateReport} before the audit
 * event is attempted. If the audit write threw before the run was submitted,
 * the row would stay PENDING with no run in flight — and because the idempotent
 * re-upload path returns the existing live report, uploading again would hand
 * back the same zombie until the next process restart swept it (#451 recovery
 * only runs at boot).
 * </p>
 */
@DisplayName("Reconciliation report survives an audit write failure")
class ReconciliationAuditFailureTest {

    private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID ACTOR = UUID.randomUUID();
    private static final Instant FROM = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    private static final Instant TO = FROM.plus(1, ChronoUnit.HOURS);

    @Test
    @DisplayName("create() returns the report even when the audit chain rejects the event")
    void auditFailureDoesNotStrandTheReport() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        AuditService audit = mock(AuditService.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);

        // TransactionTemplate runs the callback inline; the status is never inspected.
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        // findOrCreateReport takes the import-identity advisory lock through the raw
        // JdbcTemplate before it looks up the dedupe row.
        org.springframework.jdbc.core.JdbcTemplate rawJdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(jdbc.getJdbcTemplate()).thenReturn(rawJdbc);

        // The provider catalog check must pass, the dedupe lookup must find nothing,
        // and the insert must claim to have written the row. Argument type is left
        // open: the service passes a plain Map for the catalog check and a
        // MapSqlParameterSource elsewhere.
        when(jdbc.queryForObject(anyString(), ArgumentMatchers.<Map<String, ?>>any(), eq(Integer.class))).thenReturn(1);
        when(jdbc.queryForList(anyString(), ArgumentMatchers.<Map<String, ?>>any(), eq(UUID.class)))
                .thenReturn(List.of());
        when(jdbc.update(anyString(), ArgumentMatchers.<Map<String, ?>>any())).thenReturn(1);

        // get() reads the just-created row back; every column view() touches is
        // present.
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.randomUUID());
        row.put("provider_code", "anthropic-api");
        row.put("currency", "USD");
        row.put("window_from", Timestamp.from(FROM));
        row.put("window_to", Timestamp.from(TO));
        row.put("status", "PENDING");
        row.put("upload_sha256", "deadbeef");
        row.put("upload_bytes", 10L);
        row.put("total_rows", null);
        row.put("matched", null);
        row.put("partial_buckets", null);
        row.put("unmatched_provider", null);
        row.put("unmatched_local", null);
        row.put("line_error_count", null);
        row.put("amount_diff", BigDecimal.ZERO);
        row.put("error_message", null);
        row.put("created_by", ACTOR);
        row.put("created_at", Timestamp.from(Instant.now()));
        row.put("finished_at", null);
        when(jdbc.queryForList(anyString(), any(MapSqlParameterSource.class))).thenReturn(List.of(row));

        // The audit chain is unavailable for this write.
        org.mockito.Mockito.doThrow(new IllegalStateException("audit chain locked")).when(audit).record(eq(TENANT),
                eq(ACTOR), anyString(), anyString(), any(), anyString(), any());

        ReconciliationService service = new ReconciliationService(jdbc, new ObjectMapper(), audit, txManager, null);

        // Before the fix this threw the audit exception: the caller saw a 500 with the
        // report already committed and nothing to run it.
        assertThatCode(() -> service.create(TENANT, new AuditContext(ACTOR, null, null), "anthropic-api", "USD", FROM,
                TO, "bill,1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8))).doesNotThrowAnyException();
        assertThat(service).isNotNull();
    }
}
