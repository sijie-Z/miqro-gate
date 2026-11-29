package com.miqroera.miqrokey.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * V85 (ADR-0029 §4 step 1): the quota scope enumerations gain
 * {@code VIRTUAL_KEY}.
 *
 * <p>
 * The migration must be invisible to existing USER/PROJECT rows (empty database
 * and an already-migrated V84 database carrying data), make VIRTUAL_KEY rows
 * insertable in both tables, and keep rejecting values outside the widened
 * enumeration. The unique key and indexes are deliberately untouched.
 * </p>
 */
@DisplayName("V85 quota virtual-key scope (ADR-0029)")
class V85QuotaScopeMigrationTest extends AbstractPostgresTest {

    private static final UUID TENANT = UUID.fromString("1e000000-0000-4000-8000-00000000d085");
    private static final UUID ADMIN = UUID.fromString("1e000000-0000-4000-8000-00000000a085");
    private static final UUID USER_SCOPE = UUID.fromString("1e000000-0000-4000-8000-000000000085");
    private static final UUID PROJECT_SCOPE = UUID.fromString("1e000000-0000-4000-8000-000000000086");
    private static final UUID KEY_SCOPE = UUID.fromString("1e000000-0000-4000-8000-000000000087");

    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    private final List<String> createdSchemas = new ArrayList<>();

    @AfterEach
    void dropIsolatedSchemas() {
        for (String schema : createdSchemas) {
            try {
                jdbc.getJdbcTemplate().execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            } catch (Exception e) {
                // best-effort cleanup — don't fail the test
            }
        }
        createdSchemas.clear();
    }

    private String createSchema(String prefix) {
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.getJdbcTemplate().execute("CREATE SCHEMA " + schema);
        createdSchemas.add(schema);
        return schema;
    }

    private void migrateTo(String schema, String targetVersion) {
        Flyway.configure().dataSource(dataSource).defaultSchema(schema).schemas(schema).createSchemas(false)
                .locations("classpath:db/migration").target(targetVersion).load().migrate();
    }

    // ------------------------------------------------------------------
    // 1. Current schema: V85 applied, both CHECKs widened, everything else
    // unchanged.
    // ------------------------------------------------------------------

    @Test
    @DisplayName("empty database: V85 applied and both scope CHECKs accept VIRTUAL_KEY")
    void emptyDatabaseHasWidenedChecks() {
        Integer applied = jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '85' AND success = true",
                new MapSqlParameterSource(), Integer.class);
        assertThat(applied).as("V85 must be recorded as successful").isEqualTo(1);

        assertThat(constraintDefinition("quota_rules", "quota_rules_scope_type_check")).contains("'USER'", "'PROJECT'",
                "'VIRTUAL_KEY'");
        assertThat(constraintDefinition("quota_enforcement", "quota_enforcement_scope_type_check")).contains("'USER'",
                "'PROJECT'", "'VIRTUAL_KEY'");

        // Only the enum widened: the natural key (V23) still exists unchanged.
        String unique = jdbc.queryForObject("""
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                 WHERE conrelid = 'quota_rules'::regclass AND contype = 'u' AND conname = 'uq_quota_rule'
                """, new MapSqlParameterSource(), String.class);
        assertThat(unique).contains("tenant_id", "scope_type", "scope_id", "metric", "period");

        // The migration must not touch the existing indexes either.
        assertThat(indexNames("quota_rules")).contains("idx_quota_rule_scope");
        assertThat(indexNames("quota_enforcement")).contains("idx_quota_enforcement_scope");
    }

    @Test
    @DisplayName("VIRTUAL_KEY rows are insertable in both tables; unknown values stay rejected")
    void virtualKeyRowsAcceptedAndUnknownValuesRejected() {
        UUID tenant = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        seedTenantAndUser("public", tenant, admin);

        assertThatCode(() -> insertRule("public", tenant, admin, UUID.randomUUID(), "VIRTUAL_KEY", KEY_SCOPE))
                .doesNotThrowAnyException();
        assertThatCode(() -> insertEnforcement("public", tenant, UUID.randomUUID(), "VIRTUAL_KEY", KEY_SCOPE))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> insertRule("public", tenant, admin, UUID.randomUUID(), "TEAM", UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("quota_rules_scope_type_check");
        assertThatThrownBy(() -> insertEnforcement("public", tenant, UUID.randomUUID(), "TEAM", UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("quota_enforcement_scope_type_check");

        cleanPublic(tenant);
    }

    // ------------------------------------------------------------------
    // 2. V84 -> V85 upgrade with existing rows.
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("V84 -> V85 upgrade with existing data")
    class UpgradeFromV84 {

        @Test
        @DisplayName("USER/PROJECT rows survive and VIRTUAL_KEY becomes insertable")
        void legacyRowsSurviveAndVirtualKeyIsAccepted() {
            String schema = createSchema("v85up");
            migrateTo(schema, "84");
            seedTenantAndUser(schema, TENANT, ADMIN);

            UUID userRule = UUID.randomUUID();
            UUID projectRule = UUID.randomUUID();
            UUID userVerdict = UUID.randomUUID();
            UUID projectVerdict = UUID.randomUUID();
            insertRule(schema, TENANT, ADMIN, userRule, "USER", USER_SCOPE);
            insertRule(schema, TENANT, ADMIN, projectRule, "PROJECT", PROJECT_SCOPE);
            insertEnforcement(schema, TENANT, userVerdict, "USER", USER_SCOPE);
            insertEnforcement(schema, TENANT, projectVerdict, "PROJECT", PROJECT_SCOPE);

            migrateTo(schema, "85");

            assertThat(ruleScope(schema, userRule)).isEqualTo("USER");
            assertThat(ruleScope(schema, projectRule)).isEqualTo("PROJECT");
            assertThat(count(schema, "quota_rules")).isEqualTo(2);
            assertThat(count(schema, "quota_enforcement")).isEqualTo(2);

            UUID keyRule = UUID.randomUUID();
            UUID keyVerdict = UUID.randomUUID();
            insertRule(schema, TENANT, ADMIN, keyRule, "VIRTUAL_KEY", KEY_SCOPE);
            insertEnforcement(schema, TENANT, keyVerdict, "VIRTUAL_KEY", KEY_SCOPE);
            assertThat(ruleScope(schema, keyRule)).isEqualTo("VIRTUAL_KEY");
            assertThat(count(schema, "quota_enforcement")).isEqualTo(3);

            assertThatThrownBy(() -> insertRule(schema, TENANT, ADMIN, UUID.randomUUID(), "TEAM", UUID.randomUUID()))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("quota_rules_scope_type_check");
            assertThatThrownBy(() -> insertEnforcement(schema, TENANT, UUID.randomUUID(), "TEAM", UUID.randomUUID()))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("quota_enforcement_scope_type_check");
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private String constraintDefinition(String table, String constraint) {
        return jdbc.queryForObject("""
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                 WHERE conrelid = CAST(:table AS regclass) AND conname = :constraint
                """, new MapSqlParameterSource("table", table).addValue("constraint", constraint), String.class);
    }

    private List<String> indexNames(String table) {
        return jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = :table",
                Map.of("table", table), String.class);
    }

    private void insertRule(String schema, UUID tenant, UUID admin, UUID rule, String scopeType, UUID scopeId) {
        jdbc.update(
                "INSERT INTO " + schema + ".quota_rules "
                        + "(id, tenant_id, scope_type, scope_id, metric, period, limit_value, warn_percent, status, "
                        + "created_by, version, created_at, updated_at, action) "
                        + "VALUES (:id, :tenant, :scopeType, :scopeId, 'TOKENS', 'DAILY', 500, 80, 'ACTIVE', :admin, "
                        + "0, now(), now(), 'REJECT')",
                new MapSqlParameterSource("id", rule).addValue("tenant", tenant).addValue("scopeType", scopeType)
                        .addValue("scopeId", scopeId).addValue("admin", admin));
    }

    private void insertEnforcement(String schema, UUID tenant, UUID rule, String scopeType, UUID scopeId) {
        jdbc.update(
                "INSERT INTO " + schema + ".quota_enforcement "
                        + "(rule_id, tenant_id, scope_type, scope_id, metric, period, window_end, blocked_at) "
                        + "VALUES (:rule, :tenant, :scopeType, :scopeId, 'TOKENS', 'DAILY', :windowEnd, now())",
                new MapSqlParameterSource("rule", rule).addValue("tenant", tenant).addValue("scopeType", scopeType)
                        .addValue("scopeId", scopeId)
                        .addValue("windowEnd", Timestamp.from(Instant.now().plusSeconds(3600))));
    }

    private void seedTenantAndUser(String schema, UUID tenant, UUID user) {
        jdbc.update(
                "INSERT INTO " + schema + ".tenants " + "(id, code, name, status, version, created_at, updated_at) "
                        + "VALUES (:id, :code, 'V85 Tenant', 'ACTIVE', 0, now(), now())",
                new MapSqlParameterSource("id", tenant).addValue("code", "v85-" + tenant));
        jdbc.update(
                "INSERT INTO " + schema + ".users "
                        + "(id, tenant_id, username, display_name, password_hash, role, status, must_change_password, "
                        + "failed_login_count, version, created_at, updated_at) "
                        + "VALUES (:id, :tenant, :username, 'V85 Admin', 'x', 'SYSTEM_ADMIN', 'ACTIVE', false, 0, 0, "
                        + "now(), now())",
                new MapSqlParameterSource("id", user).addValue("tenant", tenant).addValue("username",
                        "v85-admin-" + user));
    }

    private String ruleScope(String schema, UUID rule) {
        return jdbc.queryForObject("SELECT scope_type FROM " + schema + ".quota_rules WHERE id = :id",
                new MapSqlParameterSource("id", rule), String.class);
    }

    private int count(String schema, String table) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM " + schema + "." + table, new MapSqlParameterSource(),
                Integer.class);
        return count == null ? 0 : count;
    }

    /** Removes the public-schema rows this class's direct-insert test created. */
    private void cleanPublic(UUID tenant) {
        jdbc.update("DELETE FROM quota_enforcement WHERE tenant_id = :tenant",
                new MapSqlParameterSource("tenant", tenant));
        jdbc.update("DELETE FROM quota_rules WHERE tenant_id = :tenant", new MapSqlParameterSource("tenant", tenant));
        jdbc.update("DELETE FROM users WHERE tenant_id = :tenant", new MapSqlParameterSource("tenant", tenant));
        jdbc.update("DELETE FROM tenants WHERE id = :tenant", new MapSqlParameterSource("tenant", tenant));
    }
}
