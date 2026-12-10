package com.miqroera.miqrokey.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V87: the per-key request-side cache-injection switch (ADR-0023).
 *
 * <p>
 * The migration only adds {@code virtual_keys.cache_injection_policy}: a NOT
 * NULL {@code varchar(16)} defaulting to {@code OFF} and constrained to the two
 * policy values. Pinning the shape here keeps a future edit from widening the
 * column or silently changing the default.
 * </p>
 */
@DisplayName("V87 virtual key cache injection policy")
class V87VirtualKeyCacheInjectionPolicyTest extends AbstractPostgresTest {

    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    @Test
    @DisplayName("the column is NOT NULL varchar(16) defaulting to OFF")
    void columnShape() {
        Map<String, Object> column = jdbc.getJdbcTemplate()
                .queryForMap("SELECT data_type, character_maximum_length, is_nullable, column_default"
                        + " FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = 'virtual_keys'"
                        + " AND column_name = 'cache_injection_policy'");
        assertThat(column.get("data_type")).isEqualTo("character varying");
        assertThat(((Number) column.get("character_maximum_length")).intValue()).isEqualTo(16);
        assertThat(column.get("is_nullable")).isEqualTo("NO");
        assertThat(String.valueOf(column.get("column_default"))).contains("'OFF'");
    }

    @Test
    @DisplayName("a CHECK constraint restricts the policy to OFF and BREAKPOINTS")
    void checkConstraint() {
        String definition = jdbc.getJdbcTemplate().queryForObject("""
                SELECT pg_get_constraintdef(c.oid)
                FROM pg_constraint c
                JOIN pg_class t ON t.oid = c.conrelid
                WHERE t.relname = 'virtual_keys' AND c.contype = 'c'
                  AND pg_get_constraintdef(c.oid) LIKE '%cache_injection_policy%'
                """, String.class);
        assertThat(definition).contains("cache_injection_policy").contains("OFF").contains("BREAKPOINTS");
    }
}
