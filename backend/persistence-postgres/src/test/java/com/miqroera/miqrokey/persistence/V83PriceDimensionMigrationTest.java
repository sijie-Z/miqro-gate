package com.miqroera.miqrokey.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * V83 (ADR-0028 §4 step 1): per-call pricing schema.
 *
 * <p>
 * Covers the two migration shapes the ADR requires — empty database and a
 * database that already carries V82 data — plus every negative case each CHECK
 * exists to reject. The checks are the whole point of this migration: a
 * {@code PER_CALL} row attached to a concrete model, a wildcard token row, or a
 * per-call row with a tier would all make {@code unit_price} mean something it
 * does not say.
 * </p>
 */
@DisplayName("V83 per-call pricing schema (ADR-0028)")
class V83PriceDimensionMigrationTest extends AbstractPostgresTest {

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

    private UUID seedProviderAndProduct(String schema) {
        UUID provider = UUID.randomUUID();
        UUID product = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO " + schema + ".providers (id, slug, display_name, status, version) "
                        + "VALUES (:id, :slug, 'V83 Provider', 'ACTIVE', 0)",
                new MapSqlParameterSource("id", provider).addValue("slug", "v83-" + provider));
        jdbc.update(
                "INSERT INTO " + schema + ".provider_products "
                        + "(id, provider_id, product_code, display_name, billing_mode, credential_topology, "
                        + "supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version) "
                        + "VALUES (:id, :providerId, :code, 'V83 Product', 'PAYG', 'SINGLE_SHARED', "
                        + "'[\"messages\"]', '[{\"url\":\"https://api.test.example\"}]', '{\"type\":\"bearer\"}', "
                        + "'VERIFIED', 0)",
                new MapSqlParameterSource("id", product).addValue("providerId", provider).addValue("code",
                        "v83-" + product));
        return product;
    }

    // ------------------------------------------------------------------
    // 1. Current schema (empty-database shape): V83 applied, columns and
    // constraints exist with the expected nullability.
    // ------------------------------------------------------------------

    @Test
    @DisplayName("empty database: V83 applied and both tables carry the new columns")
    void emptyDatabaseHasV83Columns() {
        Integer applied = jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '83' AND success = true", Map.of(),
                Integer.class);
        assertThat(applied).as("V83 must be recorded as successful").isEqualTo(1);

        assertThat(columnNames("price_snapshot")).as("price_dimension renamed from token_type, price_unit added")
                .contains("price_dimension", "price_unit").doesNotContain("token_type");

        assertThat(columnNames("usage_event")).contains("web_search_calls", "web_fetch_calls", "price_web_search_call",
                "price_web_fetch_call");
        assertThat(columnNames("request_usage_records")).contains("web_search_calls", "web_fetch_calls");

        for (String column : List.of("web_search_calls", "web_fetch_calls", "price_web_search_call",
                "price_web_fetch_call")) {
            assertThat(nullable("usage_event", column)).as("%s must be nullable (NULL = not reported)", column)
                    .isEqualTo("YES");
        }
        for (String column : List.of("web_search_calls", "web_fetch_calls")) {
            assertThat(nullable("request_usage_records", column)).as("%s must be nullable", column).isEqualTo("YES");
        }
    }

    // ------------------------------------------------------------------
    // 2. V82 → V83 upgrade with legacy rows
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("V82 → V83 upgrade with existing data")
    class UpgradeFromV82 {

        @Test
        @DisplayName("legacy rows keep their dimension/source and read PER_MILLION_TOKENS")
        void legacyRowsBecomePerMillionTokens() {
            String schema = createSchema("v83up_legacy");
            migrateTo(schema, "82");
            UUID productId = seedProviderAndProduct(schema);

            UUID legacyId = UUID.randomUUID();
            jdbc.update(
                    "INSERT INTO " + schema + ".price_snapshot "
                            + "(id, provider_product_id, model_id, token_type, currency, unit_price, source) "
                            + "VALUES (:id, :productId, 'legacy-model', 'INPUT', 'CNY', 1.5, 'OFFICIAL')",
                    new MapSqlParameterSource("id", legacyId).addValue("productId", productId));

            migrateTo(schema, "83");

            Map<String, Object> row = jdbc.getJdbcTemplate()
                    .queryForMap("SELECT * FROM " + schema + ".price_snapshot WHERE id = ?", legacyId);
            assertThat(row.get("price_dimension")).as("dimension value survives the rename").isEqualTo("INPUT");
            assertThat(row.get("price_unit")).as("stock rows default to the only unit they ever meant")
                    .isEqualTo("PER_MILLION_TOKENS");
            assertThat(row.get("source")).isEqualTo("OFFICIAL");
            assertThat((BigDecimal) row.get("unit_price")).isEqualByComparingTo("1.5");

            String indexDef = jdbc.getJdbcTemplate().queryForObject(
                    "SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND tablename = 'price_snapshot' "
                            + "AND indexname = 'idx_price_snapshot_lookup'",
                    String.class, schema);
            assertThat(indexDef).as("the V79 index follows the column rename").contains("price_dimension");

            assertThat(columnNames(schema, "request_usage_records"))
                    .as("ADD COLUMN on the partitioned table propagates to partitions")
                    .contains("web_search_calls", "web_fetch_calls");
            assertThat(columnNames(schema, "request_usage_records_default"))
                    .as("the default partition itself must carry the new columns")
                    .contains("web_search_calls", "web_fetch_calls");
            assertThat(columnNames(schema, "request_usage_records")).doesNotContain("token_type");
        }

        @Test
        @DisplayName("a pre-existing model_id = '*' row aborts V83 instead of being reinterpreted")
        void preExistingWildcardRowAbortsMigration() {
            String schema = createSchema("v83up_wildcard");
            migrateTo(schema, "82");
            UUID productId = seedProviderAndProduct(schema);

            jdbc.update(
                    "INSERT INTO " + schema + ".price_snapshot "
                            + "(id, provider_product_id, model_id, token_type, currency, unit_price, source) "
                            + "VALUES (:id, :productId, '*', 'INPUT', 'CNY', 2, 'MANUAL')",
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", productId));

            assertThatThrownBy(() -> migrateTo(schema, "83"))
                    .as("V83 must refuse to silently turn a literal '*' model into a wildcard")
                    .isInstanceOf(FlywayException.class).hasMessageContaining("model_id = '*'");
        }
    }

    // ------------------------------------------------------------------
    // 3. CHECK constraints (negative cases from ADR-0028 §4 step 1)
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("CHECK constraints")
    class Constraints {

        private UUID providerId;
        private UUID productId;

        private void seed() {
            providerId = UUID.randomUUID();
            productId = UUID.randomUUID();
            jdbc.update(
                    "INSERT INTO providers (id, slug, display_name, status, version) "
                            + "VALUES (:id, :slug, 'V83 Check Provider', 'ACTIVE', 0)",
                    new MapSqlParameterSource("id", providerId).addValue("slug", "v83chk-" + providerId));
            jdbc.update("INSERT INTO provider_products "
                    + "(id, provider_id, product_code, display_name, billing_mode, credential_topology, "
                    + "supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version) "
                    + "VALUES (:id, :providerId, :code, 'V83 Check Product', 'PAYG', 'SINGLE_SHARED', "
                    + "'[\"messages\"]', '[{\"url\":\"https://api.test.example\"}]', '{\"type\":\"bearer\"}', "
                    + "'VERIFIED', 0)",
                    new MapSqlParameterSource("id", productId).addValue("providerId", providerId).addValue("code",
                            "v83chk-" + productId));
        }

        @AfterEach
        void clean() {
            if (productId != null) {
                jdbc.update("DELETE FROM price_snapshot WHERE provider_product_id = :id",
                        new MapSqlParameterSource("id", productId));
                jdbc.update("DELETE FROM provider_products WHERE id = :id", new MapSqlParameterSource("id", productId));
                jdbc.update("DELETE FROM providers WHERE id = :id", new MapSqlParameterSource("id", providerId));
            }
        }

        private MapSqlParameterSource row(String modelId, String dimension, String unit, String source) {
            return new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("productId", productId)
                    .addValue("modelId", modelId).addValue("dimension", dimension).addValue("unit", unit)
                    .addValue("source", source);
        }

        private void insert(MapSqlParameterSource params) {
            jdbc.update("""
                    INSERT INTO price_snapshot
                        (id, provider_product_id, model_id, price_dimension, price_unit, currency, unit_price, source)
                    VALUES (:id, :productId, :modelId, :dimension, :unit, 'CNY', 0.01, :source)
                    """, params);
        }

        private void insertWithTier(MapSqlParameterSource params, long tierFrom) {
            jdbc.update("""
                    INSERT INTO price_snapshot
                        (id, provider_product_id, model_id, price_dimension, price_unit, currency, unit_price,
                         source, tier_from_tokens)
                    VALUES (:id, :productId, :modelId, :dimension, :unit, 'CNY', 0.01, :source, :tierFrom)
                    """, params.addValue("tierFrom", tierFrom));
        }

        @Test
        @DisplayName("PER_CALL with a concrete model is rejected")
        void perCallRequiresWildcardModel() {
            seed();
            assertThatThrownBy(() -> insert(row("some-model", "WEB_SEARCH_CALL", "PER_CALL", "MANUAL")))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_price_snapshot_per_call_implies_wildcard");
        }

        @Test
        @DisplayName("model_id = '*' with PER_MILLION_TOKENS is rejected")
        void wildcardRequiresPerCallUnit() {
            seed();
            assertThatThrownBy(() -> insert(row("*", "INPUT", "PER_MILLION_TOKENS", "MANUAL")))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_price_snapshot_wildcard_implies_per_call");
        }

        @Test
        @DisplayName("WEB_SEARCH_CALL with PER_MILLION_TOKENS is rejected")
        void perCallDimensionRequiresPerCallUnit() {
            seed();
            assertThatThrownBy(() -> insert(row("*", "WEB_SEARCH_CALL", "PER_MILLION_TOKENS", "MANUAL")))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_price_snapshot_unit_matches_dimension");
        }

        @Test
        @DisplayName("INPUT with PER_CALL is rejected")
        void tokenDimensionRejectsPerCallUnit() {
            seed();
            assertThatThrownBy(() -> insert(row("*", "INPUT", "PER_CALL", "MANUAL")))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_price_snapshot_unit_matches_dimension");
        }

        @Test
        @DisplayName("PER_CALL with a tier is rejected")
        void perCallMustBeFlat() {
            seed();
            assertThatThrownBy(() -> insertWithTier(row("*", "WEB_SEARCH_CALL", "PER_CALL", "MANUAL"), 0L))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_price_snapshot_per_call_flat");
        }

        @Test
        @DisplayName("PER_CALL with source = OFFICIAL is rejected")
        void perCallMustBeManual() {
            seed();
            assertThatThrownBy(() -> insert(row("*", "WEB_SEARCH_CALL", "PER_CALL", "OFFICIAL")))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_price_snapshot_per_call_manual");
        }

        @Test
        @DisplayName("an unknown price_unit is rejected")
        void unknownUnitIsRejected() {
            seed();
            assertThatThrownBy(() -> insert(row("*", "WEB_SEARCH_CALL", "PER_HOUR", "MANUAL")))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("ck_price_snapshot_price_unit");
        }

        @Test
        @DisplayName("a product-level MANUAL flat per-call row is accepted")
        void validPerCallRowIsAccepted() {
            seed();
            assertThatCode(() -> insert(row("*", "WEB_SEARCH_CALL", "PER_CALL", "MANUAL"))).doesNotThrowAnyException();
        }
    }

    private List<String> columnNames(String table) {
        return jdbc.queryForList("SELECT column_name FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = :t", Map.of("t", table), String.class);
    }

    private List<String> columnNames(String schema, String table) {
        return jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns " + "WHERE table_schema = :s AND table_name = :t",
                new MapSqlParameterSource("s", schema).addValue("t", table), String.class);
    }

    private String nullable(String table, String column) {
        return jdbc.queryForObject(
                "SELECT is_nullable FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = :t AND column_name = :c",
                new MapSqlParameterSource("t", table).addValue("c", column), String.class);
    }
}
