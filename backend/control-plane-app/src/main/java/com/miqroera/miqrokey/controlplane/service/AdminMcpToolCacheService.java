package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.domain.model.McpTool;
import com.miqroera.miqrokey.domain.model.McpToolCachePolicy;
import com.miqroera.miqrokey.domain.repository.McpServiceRepository;
import com.miqroera.miqrokey.domain.repository.McpToolCachePolicyRepository;
import com.miqroera.miqrokey.domain.repository.McpToolRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Per-tool read-only gateway cache attestation service (ADR-0031 D6, V91).
 * Mirrors {@link AdminMcpToolRetryService}: strict tenant/service scoping,
 * fail-closed TTL validation, hash-chained audit event, and AFTER_COMMIT route
 * snapshot refresh.
 */
@Service
public class AdminMcpToolCacheService {

    private final McpServiceRepository serviceRepository;
    private final McpToolRepository toolRepository;
    private final McpToolCachePolicyRepository cachePolicyRepository;
    private final AuditService auditService;
    private final RouteRefreshPublisher routeRefreshPublisher;

    public AdminMcpToolCacheService(McpServiceRepository serviceRepository, McpToolRepository toolRepository,
            McpToolCachePolicyRepository cachePolicyRepository, AuditService auditService,
            RouteRefreshPublisher routeRefreshPublisher) {
        this.serviceRepository = serviceRepository;
        this.toolRepository = toolRepository;
        this.cachePolicyRepository = cachePolicyRepository;
        this.auditService = auditService;
        this.routeRefreshPublisher = routeRefreshPublisher;
    }

    public McpToolCachePolicy view(UUID tenantId, UUID serviceId, UUID toolId) {
        requireTool(tenantId, serviceId, toolId);
        return cachePolicyRepository.find(tenantId, toolId).orElse(McpToolCachePolicy.disabled());
    }

    @Transactional
    public McpToolCachePolicy configure(UUID tenantId, UUID adminId, UUID serviceId, UUID toolId,
            ToolCachePolicyRequest requested, String requestId) {
        McpTool tool = requireTool(tenantId, serviceId, toolId);
        McpToolCachePolicy policy = build(requested);
        McpToolCachePolicy stored = cachePolicyRepository.update(tenantId, toolId, policy);
        auditService.record(tenantId, adminId, "MCP_TOOL_CACHE_UPDATE", "MCP_TOOL", toolId,
                AuditSummaries.summary("tool", tool.toolName(), "cacheableReadOnly", stored.cacheableReadOnly(),
                        "cacheTtlSeconds", stored.cacheTtlSeconds()),
                requestId);
        routeRefreshPublisher.publishChanged();
        return stored;
    }

    /** Raw request shape (defaults to disabled). */
    public record ToolCachePolicyRequest(Boolean cacheableReadOnly, Integer cacheTtlSeconds) {
    }

    private static McpToolCachePolicy build(ToolCachePolicyRequest r) {
        if (r == null) {
            return McpToolCachePolicy.disabled();
        }
        boolean enabled = Boolean.TRUE.equals(r.cacheableReadOnly());
        if (!enabled) {
            return McpToolCachePolicy.disabled();
        }
        Integer ttl = r.cacheTtlSeconds();
        if (ttl == null || ttl <= 0 || ttl > McpToolCachePolicy.MAX_TTL_SECONDS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TOOL_CACHE_POLICY_INVALID", "cacheTtlSeconds must be 1.."
                    + McpToolCachePolicy.MAX_TTL_SECONDS + " when cacheableReadOnly is true");
        }
        return new McpToolCachePolicy(true, ttl);
    }

    private McpTool requireTool(UUID tenantId, UUID serviceId, UUID toolId) {
        serviceRepository.findByIdAndTenantId(serviceId, tenantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MCP_SERVICE_NOT_FOUND", "MCP 服务不存在。"));
        McpTool tool = toolRepository.findByIdAndTenantId(toolId, tenantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TOOL_NOT_FOUND", "工具不存在。"));
        if (!tool.mcpServiceId().equals(serviceId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOOL_NOT_FOUND", "工具不存在。");
        }
        return tool;
    }
}
