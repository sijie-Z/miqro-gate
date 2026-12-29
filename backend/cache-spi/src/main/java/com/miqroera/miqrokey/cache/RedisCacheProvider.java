package com.miqroera.miqrokey.cache;

import com.miqroera.miqrokey.domain.cache.CacheKey;
import com.miqroera.miqrokey.domain.usage.TokenBucket;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Optional L2 Redis / Valkey response cache provider (ADR-0031 D7b).
 *
 * <p>
 * Disabled by default: only activated when {@code miqrokey.cache.enabled=true},
 * {@code miqrokey.cache.l2.enabled=true}, and
 * {@code miqrokey.cache.l2.provider=redis}. Default deployments remain
 * single-node zero-middleware PostgreSQL ({@link PostgresCacheProvider}).
 * </p>
 *
 * <p>
 * Payloads are stored using a length-prefixed binary-safe envelope
 * ({@code [4-byte big-endian metaLen][UTF-8 meta JSON][raw body bytes]}) so
 * exact SSE/UTF-8 response bytes are replayed without Base64 expansion. All
 * operations fail open (returning {@link Lookup#miss()} or no-op on transient
 * Redis errors) so cache outages never fail proxied requests, and bodies are
 * never logged.
 * </p>
 */
public final class RedisCacheProvider implements GatewayResponseCache, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheProvider.class);

    public static final String DEFAULT_KEY_PREFIX = "miqrokey:cache";
    public static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofSeconds(2);
    private static final long PROJECT_INDEX_GRACE_MS = 60_000L;

    private static final TypeReference<Map<String, List<String>>> HEADER_MAP_TYPE = new TypeReference<>() {
    };

    private final RedisOperations ops;
    private final ObjectMapper objectMapper;
    private final String keyPrefix;
    private final Duration ttl;

    RedisCacheProvider(RedisOperations ops, ObjectMapper objectMapper, String keyPrefix, Duration ttl) {
        this.ops = Objects.requireNonNull(ops, "ops");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.keyPrefix = (keyPrefix == null || keyPrefix.isBlank()) ? DEFAULT_KEY_PREFIX : keyPrefix.trim();
        this.ttl = (ttl != null && !ttl.isZero() && !ttl.isNegative()) ? ttl : Duration.ofSeconds(300);
    }

    /**
     * Connects to Redis / Valkey using Lettuce ({@code redis://} or
     * {@code rediss://} TLS URI).
     */
    public static RedisCacheProvider connect(String uri, String keyPrefix, Duration ttl, Duration commandTimeout,
            ObjectMapper objectMapper) {
        if (uri == null || uri.isBlank()) {
            throw new IllegalStateException(
                    "miqrokey.cache.l2.provider=redis requires miqrokey.cache.l2.redis.uri (e.g. redis://localhost:6379)");
        }
        Duration effectiveTimeout = (commandTimeout != null && !commandTimeout.isZero() && !commandTimeout.isNegative())
                ? commandTimeout
                : DEFAULT_COMMAND_TIMEOUT;
        RedisURI redisUri = RedisURI.create(uri.trim());
        redisUri.setTimeout(effectiveTimeout);
        RedisClient client = RedisClient.create(redisUri);
        try {
            StatefulRedisConnection<byte[], byte[]> connection = client.connect(ByteArrayCodec.INSTANCE);
            return new RedisCacheProvider(new LettuceRedisOperations(client, connection), objectMapper, keyPrefix, ttl);
        } catch (RuntimeException e) {
            try {
                client.shutdown();
            } catch (Exception ignored) {
                // Best-effort cleanup on failed initial connect.
            }
            throw e;
        }
    }

    @Override
    public Lookup get(UUID tenantId, CacheKey key) {
        if (tenantId == null || key == null) {
            return Lookup.miss();
        }
        try {
            byte[] payload = ops.get(entryKey(tenantId, key));
            if (payload == null) {
                return Lookup.miss();
            }
            CachedResponse response = decode(payload);
            if (response == null) {
                log.warn("Corrupt Redis cache entry for key {}; treating as miss", key.hex());
                return Lookup.miss();
            }
            return new Lookup(Optional.of(response), LookupLevel.L2_HIT);
        } catch (Exception e) {
            log.warn("Redis cache read failed for key {}; treating as miss: {}", key.hex(), e.getMessage());
            return Lookup.miss();
        }
    }

    @Override
    public void put(CacheKey key, UUID tenantId, UUID virtualKeyId, UUID projectId, UUID productId, String modelId,
            CachedResponse response) {
        if (tenantId == null || key == null || response == null) {
            return;
        }
        try {
            byte[] k = entryKey(tenantId, key);
            byte[] payload = encode(response);
            long ttlMs = Math.max(1L, ttl.toMillis());
            ops.psetex(k, ttlMs, payload);
            if (projectId != null) {
                byte[] projKey = projectIndexKey(tenantId, projectId);
                ops.sadd(projKey, k);
                ops.pexpire(projKey, ttlMs + PROJECT_INDEX_GRACE_MS);
            }
        } catch (Exception e) {
            log.warn("Redis cache write failed for key {}: {}", key.hex(), e.getMessage());
        }
    }

    @Override
    public void invalidateProject(UUID tenantId, UUID projectId) {
        if (tenantId == null || projectId == null) {
            return;
        }
        try {
            byte[] projKey = projectIndexKey(tenantId, projectId);
            Set<byte[]> members = ops.smembers(projKey);
            List<byte[]> toDelete = new ArrayList<>((members != null ? members.size() : 0) + 1);
            if (members != null) {
                toDelete.addAll(members);
            }
            toDelete.add(projKey);
            ops.del(toDelete.toArray(new byte[0][]));
        } catch (Exception e) {
            log.warn("Redis cache project invalidation failed for project {}: {}", projectId, e.getMessage());
        }
    }

    @Override
    public void invalidateL1Project(UUID tenantId, UUID projectId) {
        // L2-only provider holds no in-memory L1 state.
    }

    @Override
    public long l1Size() {
        return 0;
    }

    @Override
    public void close() {
        try {
            ops.close();
        } catch (Exception e) {
            log.warn("Error closing Redis cache provider: {}", e.getMessage());
        }
    }

    byte[] entryKey(UUID tenantId, CacheKey key) {
        return (keyPrefix + ":e:" + tenantId + ":" + key.hex()).getBytes(StandardCharsets.UTF_8);
    }

    byte[] projectIndexKey(UUID tenantId, UUID projectId) {
        return (keyPrefix + ":p:" + tenantId + ":" + projectId).getBytes(StandardCharsets.UTF_8);
    }

    byte[] encode(CachedResponse response) {
        Map<String, Object> meta = new HashMap<>();
        meta.put("statusCode", response.statusCode());
        if (response.contentType() != null) {
            meta.put("contentType", response.contentType());
        }
        meta.put("headers", response.headers() != null ? response.headers() : Map.of());
        meta.put("complete", response.isComplete());
        if (response.usage() != null && !response.usage().isEmpty()) {
            meta.put("usage", response.usage());
        }
        byte[] metaBytes = objectMapper.writeValueAsBytes(meta);
        byte[] bodyBytes = response.body();
        ByteBuffer buf = ByteBuffer.allocate(4 + metaBytes.length + bodyBytes.length);
        buf.putInt(metaBytes.length);
        buf.put(metaBytes);
        buf.put(bodyBytes);
        return buf.array();
    }

    CachedResponse decode(byte[] payload) {
        if (payload == null || payload.length < 4) {
            return null;
        }
        int metaLen = ByteBuffer.wrap(payload, 0, 4).getInt();
        if (metaLen < 0 || 4L + metaLen > payload.length) {
            return null;
        }
        try {
            JsonNode meta = objectMapper.readTree(payload, 4, metaLen);
            if (meta == null || !meta.isObject() || !meta.has("statusCode")) {
                return null;
            }
            int statusCode = meta.get("statusCode").asInt();
            JsonNode ctNode = meta.get("contentType");
            String contentType = (ctNode != null && ctNode.isTextual()) ? ctNode.asText() : null;
            Map<String, List<String>> headers = meta.has("headers") && meta.get("headers").isObject()
                    ? objectMapper.convertValue(meta.get("headers"), HEADER_MAP_TYPE)
                    : Map.of();
            boolean complete = !meta.has("complete") || meta.get("complete").asBoolean(true);
            TokenBucket usage = parseUsage(meta.path("usage"));
            int bodyOffset = 4 + metaLen;
            int bodyLen = payload.length - bodyOffset;
            byte[] body = new byte[bodyLen];
            System.arraycopy(payload, bodyOffset, body, 0, bodyLen);
            return new CachedResponse(statusCode, contentType, headers, body, usage, complete);
        } catch (Exception e) {
            return null;
        }
    }

    private static TokenBucket parseUsage(JsonNode usage) {
        if (usage == null || usage.isMissingNode() || !usage.isObject()) {
            return TokenBucket.EMPTY;
        }
        return new TokenBucket(longOrNull(usage, "inputTokens"), longOrNull(usage, "outputTokens"),
                longOrNull(usage, "cacheCreationInputTokens"), longOrNull(usage, "cacheReadInputTokens"),
                longOrNull(usage, "promptTokens"), longOrNull(usage, "completionTokens"),
                longOrNull(usage, "totalTokens"), longOrNull(usage, "reasoningTokens"));
    }

    private static Long longOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isNumber() ? v.asLong() : null;
    }

    /**
     * Minimal binary Redis command subset for production Lettuce and unit fakes.
     */
    interface RedisOperations extends AutoCloseable {

        byte[] get(byte[] key);

        void psetex(byte[] key, long milliseconds, byte[] value);

        void sadd(byte[] key, byte[] member);

        void pexpire(byte[] key, long milliseconds);

        Set<byte[]> smembers(byte[] key);

        void del(byte[]... keys);
    }

    private static final class LettuceRedisOperations implements RedisOperations {

        private final RedisClient client;
        private final StatefulRedisConnection<byte[], byte[]> connection;
        private final RedisCommands<byte[], byte[]> commands;

        LettuceRedisOperations(RedisClient client, StatefulRedisConnection<byte[], byte[]> connection) {
            this.client = client;
            this.connection = connection;
            this.commands = connection.sync();
        }

        @Override
        public byte[] get(byte[] key) {
            return commands.get(key);
        }

        @Override
        public void psetex(byte[] key, long milliseconds, byte[] value) {
            commands.psetex(key, milliseconds, value);
        }

        @Override
        public void sadd(byte[] key, byte[] member) {
            commands.sadd(key, member);
        }

        @Override
        public void pexpire(byte[] key, long milliseconds) {
            commands.pexpire(key, milliseconds);
        }

        @Override
        public Set<byte[]> smembers(byte[] key) {
            return commands.smembers(key);
        }

        @Override
        public void del(byte[]... keys) {
            if (keys != null && keys.length > 0) {
                commands.del(keys);
            }
        }

        @Override
        public void close() {
            try {
                connection.close();
            } finally {
                client.shutdown();
            }
        }
    }
}
