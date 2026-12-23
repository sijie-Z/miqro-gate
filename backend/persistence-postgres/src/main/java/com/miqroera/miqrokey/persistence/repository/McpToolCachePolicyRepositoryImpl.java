package com.miqroera.miqrokey.persistence.repository;

import com.miqroera.miqrokey.domain.model.McpToolCachePolicy;
import com.miqroera.miqrokey.domain.repository.McpToolCachePolicyRepository;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Repository
@Transactional(readOnly = true)
public class McpToolCachePolicyRepositoryImpl implements McpToolCachePolicyRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public McpToolCachePolicyRepositoryImpl(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<McpToolCachePolicy> find(UUID tenantId, UUID mcpToolId) {
        try {
            return Optional.ofNullable(jdbc.queryForObject("""
                    SELECT cacheable_read_only, cache_ttl_seconds
                    FROM mcp_tools
                    WHERE id = :id AND tenant_id = :tenantId
                    """, new MapSqlParameterSource("id", mcpToolId).addValue("tenantId", tenantId),
                    (rs, rowNum) -> new McpToolCachePolicy(rs.getBoolean("cacheable_read_only"),
                            rs.getInt("cache_ttl_seconds"))));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    @Transactional
    public McpToolCachePolicy update(UUID tenantId, UUID mcpToolId, McpToolCachePolicy policy) {
        int ttl = policy.cacheableReadOnly() ? policy.cacheTtlSeconds() : 0;
        int rows = jdbc.update("""
                UPDATE mcp_tools
                SET cacheable_read_only = :cacheable,
                    cache_ttl_seconds = :ttl,
                    updated_at = now()
                WHERE id = :id AND tenant_id = :tenantId
                """, new MapSqlParameterSource("cacheable", policy.cacheableReadOnly()).addValue("ttl", ttl)
                .addValue("id", mcpToolId).addValue("tenantId", tenantId));
        if (rows != 1) {
            throw new IllegalStateException("MCP tool not found for cache policy update: " + mcpToolId);
        }
        return new McpToolCachePolicy(policy.cacheableReadOnly(), ttl);
    }
}
