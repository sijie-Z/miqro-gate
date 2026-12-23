package com.miqroera.miqrokey.gateway.proxy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.TreeSet;
import java.util.UUID;

/**
 * In-memory, byte-weighted short-TTL cache for MCP {@code tools/list} and
 * explicitly admin-attested read-only {@code tools/call} responses (ADR-0031
 * D6).
 *
 * <p>
 * Security &amp; compliance invariants:
 * <ul>
 * <li>Disabled by default ({@code miqrokey.gateway.mcp-cache.enabled=false}).
 * When disabled, zero lookups and zero cache allocations occur.</li>
 * <li>Strictly in-memory (bounded Caffeine byte weight); tool arguments and
 * response payloads are never persisted to PostgreSQL, logs, or audit.</li>
 * <li>{@code tools/call} is only eligible when the tool is explicitly marked
 * {@code cacheableReadOnly=true} with {@code cacheTtlSeconds > 0} in
 * {@code mcp_tools}.</li>
 * <li>Only plain JSON 200 responses that contain neither a JSON-RPC
 * {@code error} member nor {@code result.isError == true} are cached; SSE
 * responses, notifications (no {@code id}), and batch arrays are bypassed.</li>
 * <li>On hit, only the top-level JSON-RPC {@code id} field is rewritten to
 * match the caller's envelope {@code id}.</li>
 * </ul>
 * </p>
 */
@Component
public class McpResponseCache {

    public static final String CACHE_HEADER = "X-MiQroKey-Cache";
    public static final String HIT_VALUE = "mcp-hit";
    public static final String MISS_VALUE = "mcp-miss";

    private static final HexFormat HEX = HexFormat.of();

    private final boolean enabled;
    private final Duration toolsListTtl;
    private final long maxEntryBytes;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final Cache<CacheKey, CacheEntry> cache;

    @Autowired
    public McpResponseCache(@Value("${miqrokey.gateway.mcp-cache.enabled:false}") boolean enabled,
            @Value("${miqrokey.gateway.mcp-cache.tools-list-ttl:30s}") Duration toolsListTtl,
            @Value("${miqrokey.gateway.mcp-cache.max-bytes:16MB}") DataSize maxBytes,
            @Value("${miqrokey.gateway.mcp-cache.max-entry-bytes:256KB}") DataSize maxEntryBytes,
            ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.enabled = enabled;
        this.toolsListTtl = toolsListTtl == null ? Duration.ZERO : toolsListTtl;
        this.maxEntryBytes = maxEntryBytes.toBytes();
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        if (enabled && maxBytes.toBytes() > 0) {
            this.cache = Caffeine.newBuilder().maximumWeight(maxBytes.toBytes())
                    .weigher((CacheKey k, CacheEntry v) -> Math.max(1, v.body().length))
                    .expireAfter(new Expiry<CacheKey, CacheEntry>() {
                        @Override
                        public long expireAfterCreate(CacheKey key, CacheEntry value, long currentTime) {
                            return value.ttlNanos();
                        }

                        @Override
                        public long expireAfterUpdate(CacheKey key, CacheEntry value, long currentTime,
                                long currentDuration) {
                            return value.ttlNanos();
                        }

                        @Override
                        public long expireAfterRead(CacheKey key, CacheEntry value, long currentTime,
                                long currentDuration) {
                            return currentDuration;
                        }
                    }).build();
        } else {
            this.cache = null;
        }
    }

    public boolean isEnabled() {
        return enabled && cache != null;
    }

    public long maxEntryBytes() {
        return maxEntryBytes;
    }

    /**
     * Resolves cache eligibility for a parsed JSON-RPC envelope. Returns
     * {@code null} if caching is disabled or the call is not eligible.
     */
    public LookupPlan plan(UUID tenantId, UUID serviceId, String sessionScope, JsonNode envelope, String rpcMethod,
            String toolName, RouteSnapshot.McpToolRecord tool) {
        if (!isEnabled() || envelope == null || !envelope.isObject() || !envelope.has("id")) {
            return null;
        }
        JsonNode requestId = envelope.get("id");
        if (requestId == null || requestId.isNull()) {
            return null;
        }
        if ("tools/list".equals(rpcMethod)) {
            if (toolsListTtl.isZero() || toolsListTtl.isNegative()) {
                return null;
            }
            String scope = sessionScope == null ? "" : sessionScope;
            String paramsHash = hashCanonical(envelope.get("params"));
            return new LookupPlan(new CacheKey(tenantId, serviceId, scope, "tools_list", "", paramsHash), toolsListTtl,
                    requestId, "tools_list");
        }
        if ("tools/call".equals(rpcMethod) && tool != null && tool.cacheableReadOnly() && tool.cacheTtlSeconds() > 0
                && toolName != null) {
            String paramsHash = hashCanonical(envelope.get("params"));
            return new LookupPlan(new CacheKey(tenantId, serviceId, "", "tools_call", toolName, paramsHash),
                    Duration.ofSeconds(tool.cacheTtlSeconds()), requestId, "tools_call");
        }
        return null;
    }

    /**
     * Looks up a cached reply and rewrites its top-level JSON-RPC {@code id} to
     * match the caller's request {@code id}.
     */
    public byte[] get(LookupPlan plan) {
        if (!isEnabled() || plan == null) {
            return null;
        }
        CacheEntry entry = cache.getIfPresent(plan.key());
        if (entry == null) {
            count(plan.kind(), "miss");
            return null;
        }
        byte[] rewritten = rewriteId(entry.body(), plan.requestId());
        if (rewritten == null) {
            cache.invalidate(plan.key());
            count(plan.kind(), "miss");
            return null;
        }
        count(plan.kind(), "hit");
        return rewritten;
    }

    /**
     * Stores an upstream JSON response if it is HTTP 200, JSON (non-SSE), within
     * {@code maxEntryBytes}, and contains neither JSON-RPC {@code error} nor
     * {@code result.isError == true}.
     */
    public void putIfCacheable(LookupPlan plan, int status, MediaType contentType, byte[] responseBody) {
        if (!isEnabled() || plan == null || status != 200 || responseBody == null || responseBody.length == 0
                || responseBody.length > maxEntryBytes) {
            return;
        }
        if (!isPlainJson(contentType)) {
            count(plan.kind(), "bypass");
            return;
        }
        try {
            JsonNode parsed = objectMapper.readTree(responseBody);
            if (parsed == null || !parsed.isObject()) {
                return;
            }
            if (parsed.has("error") && !parsed.get("error").isNull()) {
                count(plan.kind(), "bypass");
                return;
            }
            JsonNode result = parsed.get("result");
            if (result != null && result.isObject() && result.has("isError")
                    && result.get("isError").asBoolean(false)) {
                count(plan.kind(), "bypass");
                return;
            }
            cache.put(plan.key(), new CacheEntry(responseBody.clone(), plan.ttl().toNanos()));
        } catch (RuntimeException ignored) {
            // Never cache unparseable payloads.
        }
    }

    private byte[] rewriteId(byte[] cachedBody, JsonNode callerId) {
        try {
            JsonNode parsed = objectMapper.readTree(cachedBody);
            if (!(parsed instanceof ObjectNode obj)) {
                return null;
            }
            obj.set("id", callerId);
            return objectMapper.writeValueAsBytes(obj);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isPlainJson(MediaType contentType) {
        if (contentType == null) {
            return false;
        }
        return MediaType.APPLICATION_JSON.isCompatibleWith(contentType)
                || (contentType.getSubtype() != null && contentType.getSubtype().endsWith("+json"));
    }

    private String hashCanonical(JsonNode node) {
        JsonNode canonical = canonicalize(node);
        String json = canonical == null ? "null" : canonical.toString();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private JsonNode canonicalize(JsonNode node) {
        if (node == null || node.isNull() || node.isValueNode()) {
            return node;
        }
        if (node.isArray()) {
            var arr = objectMapper.createArrayNode();
            for (JsonNode item : node) {
                arr.add(canonicalize(item));
            }
            return arr;
        }
        ObjectNode sorted = objectMapper.createObjectNode();
        TreeSet<String> names = new TreeSet<>();
        node.propertyNames().forEach(names::add);
        for (String name : names) {
            sorted.set(name, canonicalize(node.get(name)));
        }
        return sorted;
    }

    private void count(String kind, String result) {
        if (meterRegistry != null) {
            meterRegistry.counter("miqrokey.mcp.cache.requests", "kind", kind, "result", result).increment();
        }
    }

    public record LookupPlan(CacheKey key, Duration ttl, JsonNode requestId, String kind) {
    }

    record CacheKey(UUID tenantId, UUID serviceId, String sessionScope, String kind, String toolName,
            String paramsSha256) {
    }

    record CacheEntry(byte[] body, long ttlNanos) {
    }
}
