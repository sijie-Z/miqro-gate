package com.miqroera.miqrokey.domain.model;

/**
 * Per-tool opt-in read-only gateway cache policy (ADR-0031 D6,
 * {@code mcp_tools} V91). Defaults to disabled
 * ({@code cacheableReadOnly = false}, {@code cacheTtlSeconds = 0}); when
 * enabled, TTL must be in {@code 1..MAX_TTL_SECONDS}.
 */
public record McpToolCachePolicy(boolean cacheableReadOnly, int cacheTtlSeconds) {

    public static final int MAX_TTL_SECONDS = 86_400;

    public McpToolCachePolicy {
        if (cacheTtlSeconds < 0 || cacheTtlSeconds > MAX_TTL_SECONDS) {
            throw new IllegalArgumentException("cacheTtlSeconds must be 0.." + MAX_TTL_SECONDS);
        }
        if (cacheableReadOnly && cacheTtlSeconds <= 0) {
            throw new IllegalArgumentException("cacheTtlSeconds must be positive when cacheableReadOnly is true");
        }
    }

    public static McpToolCachePolicy disabled() {
        return new McpToolCachePolicy(false, 0);
    }
}
