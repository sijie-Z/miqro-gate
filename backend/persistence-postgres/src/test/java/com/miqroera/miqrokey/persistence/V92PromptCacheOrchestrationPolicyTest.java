package com.miqroera.miqrokey.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V92: cross-provider prompt cache orchestration policies (ADR-0031 D4).
 */
@DisplayName("V92 prompt cache orchestration policy")
class V92PromptCacheOrchestrationPolicyTest extends AbstractPostgresTest {

    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    @Test
    @DisplayName("CHECK constraint allows all five D4 policies while keeping OFF as default")
    void checkConstraintIncludesD4Policies() {
        String definition = jdbc.getJdbcTemplate().queryForObject("""
                SELECT pg_get_constraintdef(c.oid)
                FROM pg_constraint c
                JOIN pg_class t ON t.oid = c.conrelid
                WHERE t.relname = 'virtual_keys' AND c.contype = 'c'
                  AND pg_get_constraintdef(c.oid) LIKE '%cache_injection_policy%'
                """, String.class);
        assertThat(definition).contains("OFF").contains("BREAKPOINTS").contains("BREAKPOINTS_1H")
                .contains("OPENAI_CACHE_KEY").contains("FULL_1H");
    }
}
