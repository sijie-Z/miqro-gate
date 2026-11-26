package com.miqroera.miqrokey.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.miqroera.miqrokey.domain.repository.UsageStatsRepository;
import com.miqroera.miqrokey.domain.repository.UsageStatsRepository.UsageFilter;
import com.miqroera.miqrokey.domain.usage.AdjustedUsageRow;
import com.miqroera.miqrokey.domain.usage.TokenBucket;

/**
 * ADR-0028 / V83 step 2 read path: {@code UsageStatsRepositoryImpl}'s event row
 * mapper must read the per-kind tool counters back from the columns the gateway
 * writes. A write that lands but is never read back is indistinguishable from
 * "the provider did not report it", which is the exact confusion V82 and V83
 * exist to remove.
 */
@DisplayName("Usage event per-kind tool counts read-back (ADR-0028)")
class UsageEventToolCountsReadTest extends AbstractPostgresTest {

    private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    private UsageStatsRepository repository;

    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    private UUID eventId;

    @AfterEach
    void clean() {
        if (eventId != null) {
            jdbc.update("DELETE FROM usage_event WHERE id = :id", new MapSqlParameterSource("id", eventId));
        }
    }

    @Test
    @DisplayName("reads web_search_calls and leaves an unreported web_fetch_calls null")
    void readsPerKindCountersWithNullForAnUnreportedKind() {
        String gatewayRequestId = "gw-" + UUID.randomUUID();
        eventId = insertEvent(gatewayRequestId, 2L, null, 2L);

        TokenBucket tokens = readTokens(gatewayRequestId);

        assertThat(tokens.webSearchCalls()).isEqualTo(2L);
        assertThat(tokens.webFetchCalls()).as("NULL column means unreported, not zero").isNull();
        assertThat(tokens.serverToolCalls()).isEqualTo(2L);
    }

    @Test
    @DisplayName("keeps a reported zero distinct from an unreported null")
    void keepsReportedZeroDistinctFromUnreported() {
        String zeroRequestId = "gw-zero-" + UUID.randomUUID();
        UUID zeroId = insertEvent(zeroRequestId, 0L, 0L, 0L);

        String nullRequestId = "gw-null-" + UUID.randomUUID();
        UUID nullId = insertEvent(nullRequestId, null, null, null);

        try {
            TokenBucket zero = readTokens(zeroRequestId);
            assertThat(zero.webSearchCalls()).isZero();
            assertThat(zero.webFetchCalls()).isZero();
            assertThat(zero.serverToolCalls()).isZero();

            TokenBucket unknown = readTokens(nullRequestId);
            assertThat(unknown.webSearchCalls()).isNull();
            assertThat(unknown.webFetchCalls()).isNull();
            assertThat(unknown.serverToolCalls()).isNull();
        } finally {
            jdbc.update("DELETE FROM usage_event WHERE id IN (:a, :b)",
                    new MapSqlParameterSource("a", zeroId).addValue("b", nullId));
        }
    }

    private TokenBucket readTokens(String gatewayRequestId) {
        Instant now = Instant.now();
        List<AdjustedUsageRow> rows = repository
                .findRecords(new UsageFilter(TENANT, null, now.minusSeconds(300), now.plusSeconds(300)), 0, 200);
        return rows.stream().filter(r -> gatewayRequestId.equals(r.observed().gatewayRequestId())).findFirst()
                .orElseThrow(() -> new AssertionError("event not found: " + gatewayRequestId)).observed().tokens();
    }

    private UUID insertEvent(String gatewayRequestId, Long webSearchCalls, Long webFetchCalls, Long serverToolCalls) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, is_complete, usage_missing, occurred_at,
                    server_tool_calls, web_search_calls, web_fetch_calls)
                VALUES (:id, :tenantId, :keyId, :projectId, :productId, 'read-back-model',
                    :requestId, 10, TRUE, FALSE, now(), :serverToolCalls, :webSearchCalls, :webFetchCalls)
                """,
                new MapSqlParameterSource("id", id).addValue("tenantId", TENANT)
                        .addValue("keyId", UUID.randomUUID()).addValue("projectId", UUID.randomUUID())
                        .addValue("productId", UUID.randomUUID()).addValue("requestId", gatewayRequestId)
                        .addValue("serverToolCalls", serverToolCalls).addValue("webSearchCalls", webSearchCalls)
                        .addValue("webFetchCalls", webFetchCalls));
        return id;
    }

    /** Sanity: the repository's rows are found by tenant-scoped listing at all. */
    @Test
    @DisplayName("the event is visible to the record listing used by the assertions")
    void eventIsVisibleToTheListing() {
        String gatewayRequestId = "gw-visible-" + UUID.randomUUID();
        eventId = insertEvent(gatewayRequestId, 1L, 1L, 2L);

        Instant now = Instant.now();
        List<AdjustedUsageRow> rows = repository
                .findRecords(new UsageFilter(TENANT, null, now.minusSeconds(300), now.plusSeconds(300)), 0, 200);

        assertThat(rows).extracting(r -> r.observed().gatewayRequestId()).contains(gatewayRequestId);
    }
}
