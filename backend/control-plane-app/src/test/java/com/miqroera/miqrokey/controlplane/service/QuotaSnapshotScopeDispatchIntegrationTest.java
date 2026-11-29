package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import com.miqroera.miqrokey.route.JdbcRouteSnapshotLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The route snapshot's quota map dispatch (ADR-0029 §4 step 3): VIRTUAL_KEY
 * rows land in the keys map only, and per-scope merging keeps the latest window
 * end.
 *
 * <p>
 * Before ADR-0029 the loader sent every non-USER scope into the projects map. A
 * regression there would make a key-scope verdict block a project id that
 * happens to equal the key id — silently, since both are UUIDs. The same-scope
 * merge direction test pins the V59 earliest-wins correction to latest-wins.
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag("integration")
@DisplayName("Route snapshot quota scope dispatch (PostgreSQL)")
class QuotaSnapshotScopeDispatchIntegrationTest {

    private static final UUID TENANT = UUID.fromString("1e000000-0000-4000-8000-00000000c095");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
    }

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        reset();
        jdbc.update("""
                INSERT INTO tenants (id, code, name, status, version, created_at, updated_at)
                VALUES (:id, 'adr0029-snap', 'ADR-0029 Snapshot', 'ACTIVE', 0, now(), now())
                """, new MapSqlParameterSource("id", TENANT));
    }

    @AfterEach
    void tearDown() {
        reset();
    }

    @Test
    @DisplayName("VIRTUAL_KEY 行只进 keys map，不会被读成项目（防二分回退）")
    void virtualKeyRowLandsOnlyInTheKeysMap() {
        UUID keyId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        Instant keyUntil = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.MICROS);
        // A USER and a PROJECT row as well: the key must not leak into either map,
        // and the other scopes must keep their own maps.
        insertRow(UUID.randomUUID(), "USER", userId, "DAILY", Instant.now().plusSeconds(1_800));
        insertRow(UUID.randomUUID(), "PROJECT", projectId, "DAILY", Instant.now().plusSeconds(2_400));
        insertRow(UUID.randomUUID(), "VIRTUAL_KEY", keyId, "DAILY", keyUntil);

        RouteSnapshot snapshot = load();

        assertThat(snapshot.quotaBlockedKeyUntil(keyId)).isEqualTo(keyUntil);
        assertThat(snapshot.quotaBlockedProject(keyId)).as("Key 行不得进入 projects map（旧的二分实现会把它当项目）").isFalse();
        assertThat(snapshot.quotaBlockedUser(keyId)).as("Key 行不得进入 users map").isFalse();
        assertThat(snapshot.quotaBlockedProjectUntil(projectId)).isNotNull();
        assertThat(snapshot.quotaBlockedUserUntil(userId)).isNotNull();
    }

    @Test
    @DisplayName("同一作用域多条规则 → window_end 取较晚者（ADR-0029 D2 修正 V59 的 earliest）")
    void sameScopeMergeKeepsTheLatestWindowEnd() {
        UUID userId = UUID.randomUUID();
        Instant dailyEnd = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.MICROS);
        Instant monthlyEnd = Instant.now().plusSeconds(7_200).truncatedTo(ChronoUnit.MICROS);
        // Inserted in chronological-inverse order on purpose: the merge must not
        // depend on row order.
        insertRow(UUID.randomUUID(), "USER", userId, "MONTHLY", monthlyEnd);
        insertRow(UUID.randomUUID(), "USER", userId, "DAILY", dailyEnd);

        RouteSnapshot snapshot = load();

        assertThat(snapshot.quotaBlockedUserUntil(userId)).as("作用域要所有超限规则都解除才放行：取较晚的 window_end").isEqualTo(monthlyEnd);
    }

    private void insertRow(UUID ruleId, String scopeType, UUID scopeId, String period, Instant windowEnd) {
        jdbc.update("""
                INSERT INTO quota_enforcement (rule_id, tenant_id, scope_type, scope_id, metric, period, window_end,
                    blocked_at)
                VALUES (:rule, :tenant, :scopeType, :scopeId, 'TOKENS', :period, :windowEnd, now())
                """,
                new MapSqlParameterSource("rule", ruleId).addValue("tenant", TENANT).addValue("scopeType", scopeType)
                        .addValue("scopeId", scopeId).addValue("period", period)
                        .addValue("windowEnd", Timestamp.from(windowEnd)));
    }

    private RouteSnapshot load() {
        return new JdbcRouteSnapshotLoader(jdbc, objectMapper).load(1L, Instant.now());
    }

    private void reset() {
        jdbc.update("DELETE FROM quota_enforcement WHERE tenant_id = :tenant",
                new MapSqlParameterSource("tenant", TENANT));
        jdbc.update("DELETE FROM tenants WHERE id = :id", new MapSqlParameterSource("id", TENANT));
    }
}
