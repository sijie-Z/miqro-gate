package com.miqroera.miqrokey.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * V86: the session dimension's supporting index.
 *
 * <p>
 * The migration is an index and nothing else: {@code usage_event} keeps its
 * nullable {@code session_id varchar(64)}, and no second index covers the
 * column. Pinning both halves here keeps a future edit from quietly widening
 * the migration into a table change or from duplicating the index.
 * </p>
 */
@DisplayName("V86 usage_event session index")
class V86UsageEventSessionIndexTest extends AbstractPostgresTest {

    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    @Test
    @DisplayName("the composite index exists on usage_event, is not unique, and is the only session index")
    void indexExistsWithTheExpectedShape() {
        String indexdef = jdbc.getJdbcTemplate()
                .queryForObject(
                        "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public'"
                                + " AND tablename = 'usage_event' AND indexname = 'idx_usage_event_session'",
                        String.class);
        assertThat(indexdef).contains("USING btree (tenant_id, session_id, occurred_at)");
        assertThat(indexdef).doesNotContain("UNIQUE");

        List<String> sessionIndexNames = jdbc.getJdbcTemplate().queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'"
                        + " AND tablename = 'usage_event' AND indexdef LIKE '%session_id%' ORDER BY indexname",
                String.class);
        assertThat(sessionIndexNames).as("indexes covering session_id")
                .containsExactly("idx_usage_event_cache_bust_session", "idx_usage_event_session");
    }

    @Test
    @DisplayName("the table shape is untouched: session_id stays nullable varchar(64)")
    void tableShapeIsUnchanged() {
        Map<String, Object> column = jdbc.getJdbcTemplate()
                .queryForMap("SELECT data_type, character_maximum_length, is_nullable FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = 'usage_event'"
                        + " AND column_name = 'session_id'");
        assertThat(column.get("data_type")).isEqualTo("character varying");
        assertThat(((Number) column.get("character_maximum_length")).intValue()).isEqualTo(64);
        assertThat(column.get("is_nullable")).isEqualTo("YES");
    }
}
