package com.miqroera.miqrokey.domain.repository;

import com.miqroera.miqrokey.domain.model.McpToolCachePolicy;

import java.util.Optional;
import java.util.UUID;

/**
 * Access to per-tool read-only gateway cache attestation columns on
 * {@code mcp_tools} (ADR-0031 D6, V91).
 */
public interface McpToolCachePolicyRepository {

    Optional<McpToolCachePolicy> find(UUID tenantId, UUID mcpToolId);

    McpToolCachePolicy update(UUID tenantId, UUID mcpToolId, McpToolCachePolicy policy);
}
