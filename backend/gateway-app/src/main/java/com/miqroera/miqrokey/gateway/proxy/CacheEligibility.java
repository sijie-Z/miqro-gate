package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.gateway.vkey.AuthContext;
import tools.jackson.databind.JsonNode;

/**
 * Cache engagement decision (ADR-0009, extended by ADR-0031 D1): the gateway
 * cache is DISABLED by default.
 *
 * <ul>
 * <li>{@code DISABLED} (default): never cached.</li>
 * <li>{@code ENABLED}: cached only when ALL of: client sends
 * {@code X-MiQroKey-Cacheable: 1}, body does not reference tools, and body is
 * non-empty.</li>
 * <li>{@code POLICY_EXACT_WITH_TOOLS} (ADR-0031 D1): no opt-in header required
 * ({@code X-MiQroKey-Cacheable: 0} still opts out), request {@code tools} /
 * {@code tool_choice} definitions are permitted, sampling must be deterministic
 * ({@code seed} present, OR {@code temperature} absent/null/0), and full
 * canonical body hashing replaces {@code semanticScope}.</li>
 * </ul>
 *
 * <p>
 * Cached responses are served byte-identically (SSE included); tool-call
 * responses ({@code !collector.containsToolCall()}) are never cached.
 * </p>
 */
public final class CacheEligibility {

    public static final String POLICY_DISABLED = "DISABLED";
    public static final String POLICY_ENABLED = "ENABLED";
    public static final String POLICY_EXACT_WITH_TOOLS = "POLICY_EXACT_WITH_TOOLS";

    /** Explicit client opt-in / opt-out header. */
    public static final String CACHEABLE_HEADER = "X-MiQroKey-Cacheable";

    private CacheEligibility() {
    }

    public static boolean isCacheable(AuthContext ctx, String cacheableHeaderValue, byte[] body,
            boolean hasToolFields) {
        return isCacheable(ctx, cacheableHeaderValue, body, hasToolFields, null);
    }

    public static boolean isCacheable(AuthContext ctx, String cacheableHeaderValue, byte[] body, boolean hasToolFields,
            JsonNode root) {
        if (ctx == null || ctx.key() == null || body == null || body.length == 0) {
            return false;
        }
        String policy = ctx.key().cachePolicy();
        if (POLICY_ENABLED.equals(policy)) {
            return "1".equals(cacheableHeaderValue) && !hasToolFields;
        }
        if (POLICY_EXACT_WITH_TOOLS.equals(policy)) {
            if ("0".equals(cacheableHeaderValue)) {
                return false;
            }
            return isDeterministicSampling(root);
        }
        return false;
    }

    static boolean isDeterministicSampling(JsonNode root) {
        if (root == null || !root.isObject()) {
            return false;
        }
        if (root.hasNonNull("seed")) {
            return true;
        }
        JsonNode temp = root.has("temperature")
                ? root.get("temperature")
                : root.path("generationConfig").get("temperature");
        if (temp == null || temp.isNull()) {
            return true;
        }
        return temp.isNumber() && temp.asDouble() == 0.0d;
    }
}
