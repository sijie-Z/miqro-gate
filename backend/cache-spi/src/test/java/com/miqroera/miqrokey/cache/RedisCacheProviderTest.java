package com.miqroera.miqrokey.cache;

import com.miqroera.miqrokey.domain.cache.CacheKey;
import com.miqroera.miqrokey.domain.usage.TokenBucket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link RedisCacheProvider} and {@link CacheConfig} L2 provider
 * selection (ADR-0031 D7b).
 */
@DisplayName("RedisCacheProvider & CacheConfig (ADR-0031 D7b)")
class RedisCacheProviderTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("round-trips exact SSE/UTF-8 bytes, headers, and TokenBucket usage with L2_HIT")
    void roundTripBinarySafeEnvelope() {
        InMemoryRedisOps ops = new InMemoryRedisOps();
        try (RedisCacheProvider provider = new RedisCacheProvider(ops, objectMapper, "miqrokey:test",
                Duration.ofSeconds(120))) {
            UUID tenantId = UUID.randomUUID();
            UUID projectId = UUID.randomUUID();
            CacheKey key = keyOf("anthropic:/v1/messages:claude-sonnet-4-5:hello");
            byte[] sseBody = "event: message_start\ndata: {\"text\":\"中文 — 🚀\"}\n\n".getBytes(StandardCharsets.UTF_8);
            TokenBucket usage = new TokenBucket(100L, 45L, 0L, 80L, null, null, 225L, 12L);
            CachedResponse original = new CachedResponse(200, "text/event-stream",
                    Map.of("x-upstream", List.of("v1"), "cache-control", List.of("no-cache")), sseBody, usage, true);

            provider.put(key, tenantId, UUID.randomUUID(), projectId, UUID.randomUUID(), "claude-sonnet-4-5", original);

            GatewayResponseCache.Lookup lookup = provider.get(tenantId, key);
            assertEquals(GatewayResponseCache.LookupLevel.L2_HIT, lookup.level());
            assertTrue(lookup.response().isPresent());
            CachedResponse hit = lookup.response().get();
            assertEquals(200, hit.statusCode());
            assertEquals("text/event-stream", hit.contentType());
            assertEquals(List.of("v1"), hit.headers().get("x-upstream"));
            assertArrayEquals(sseBody, hit.body());
            assertEquals(100L, hit.usage().inputTokens());
            assertEquals(45L, hit.usage().outputTokens());
            assertEquals(80L, hit.usage().cacheReadInputTokens());
            assertEquals(12L, hit.usage().reasoningTokens());
            assertTrue(hit.isComplete());
            assertEquals(120_000L, ops.lastPsetexMs);
        }
        assertTrue(ops.closed.get());
    }

    @Test
    @DisplayName("isolates entries by tenantId and evicts only target project on invalidateProject")
    void tenantIsolationAndProjectScopedInvalidation() {
        InMemoryRedisOps ops = new InMemoryRedisOps();
        try (RedisCacheProvider provider = new RedisCacheProvider(ops, objectMapper, "miqrokey:cache",
                Duration.ofSeconds(300))) {
            UUID tenantA = UUID.randomUUID();
            UUID tenantB = UUID.randomUUID();
            UUID project1 = UUID.randomUUID();
            UUID project2 = UUID.randomUUID();
            CacheKey sharedKey = keyOf("shared-digest");
            CacheKey otherKey = keyOf("other-digest");
            CachedResponse resp = new CachedResponse(200, "application/json", Map.of(),
                    "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), TokenBucket.EMPTY, true);

            provider.put(sharedKey, tenantA, UUID.randomUUID(), project1, UUID.randomUUID(), "m1", resp);
            provider.put(otherKey, tenantA, UUID.randomUUID(), project2, UUID.randomUUID(), "m1", resp);
            provider.put(sharedKey, tenantB, UUID.randomUUID(), project1, UUID.randomUUID(), "m1", resp);

            // Invalidate only (tenantA, project1)
            provider.invalidateProject(tenantA, project1);

            assertEquals(GatewayResponseCache.LookupLevel.MISS, provider.get(tenantA, sharedKey).level());
            assertEquals(GatewayResponseCache.LookupLevel.L2_HIT, provider.get(tenantA, otherKey).level());
            assertEquals(GatewayResponseCache.LookupLevel.L2_HIT, provider.get(tenantB, sharedKey).level());
        }
    }

    @Test
    @DisplayName("fails open on corrupt payloads and transient Redis outages without throwing")
    void failsOpenOnCorruptionAndOutages() {
        InMemoryRedisOps ops = new InMemoryRedisOps();
        UUID tenantId = UUID.randomUUID();
        CacheKey key = keyOf("corrupt-key");

        try (RedisCacheProvider provider = new RedisCacheProvider(ops, objectMapper, "miqrokey:cache",
                Duration.ofSeconds(300))) {
            // 1. Corrupt header length
            ops.store.put(new ByteKey(provider.entryKey(tenantId, key)), ByteBuffer.allocate(4).putInt(99999).array());
            assertEquals(GatewayResponseCache.LookupLevel.MISS, provider.get(tenantId, key).level());

            // 2. Transient Redis outage on get, put, and invalidateProject
            ops.failAll = true;
            assertEquals(GatewayResponseCache.LookupLevel.MISS, provider.get(tenantId, key).level());
            provider.put(key, tenantId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "m1",
                    new CachedResponse(200, "application/json", Map.of(), new byte[]{1, 2}, TokenBucket.EMPTY, true));
            provider.invalidateProject(tenantId, UUID.randomUUID());
        }
    }

    @Test
    @DisplayName("CaffeineCacheProvider forwards close() to AutoCloseable L2 delegate")
    void caffeineClosesDelegate() throws Exception {
        InMemoryRedisOps ops = new InMemoryRedisOps();
        RedisCacheProvider l2 = new RedisCacheProvider(ops, objectMapper, "miqrokey:cache", Duration.ofSeconds(300));
        try (CaffeineCacheProvider l1 = new CaffeineCacheProvider(l2, Duration.ofSeconds(60), 1024 * 1024)) {
            assertEquals(0L, l1.l1Size());
        }
        assertTrue(ops.closed.get());
    }

    @Test
    @DisplayName("CacheConfig defaults to postgres and fails fast on missing redis URI or unknown provider")
    void cacheConfigValidation() {
        CacheConfig config = new CacheConfig();
        ObjectProvider<DataSource> noDs = new ObjectProvider<>() {
            @Override
            public DataSource getObject() {
                return null;
            }

            @Override
            public DataSource getObject(Object... args) {
                return null;
            }

            @Override
            public DataSource getIfAvailable() {
                return null;
            }

            @Override
            public DataSource getIfUnique() {
                return null;
            }
        };

        // Default provider is postgres; without DataSource it falls back to
        // Caffeine(Noop) without touching Redis
        CacheConfig.CacheProperties defaultProps = new CacheConfig.CacheProperties(null, null);
        assertEquals("postgres", defaultProps.l2().provider());
        GatewayResponseCache defaultCache = config.gatewayResponseCache(noDs, objectMapper, defaultProps);
        assertInstanceOf(CaffeineCacheProvider.class, defaultCache);

        // provider=redis with blank URI fails fast
        CacheConfig.CacheProperties missingUri = new CacheConfig.CacheProperties(
                new CacheConfig.CacheProperties.L1(true, Duration.ofSeconds(60), null),
                new CacheConfig.CacheProperties.L2(true, Duration.ofSeconds(60), "redis",
                        new CacheConfig.CacheProperties.Redis("", "miqrokey:cache", Duration.ofSeconds(2))));
        assertThrows(IllegalStateException.class, () -> config.gatewayResponseCache(noDs, objectMapper, missingUri));

        // unknown provider fails fast
        CacheConfig.CacheProperties unknown = new CacheConfig.CacheProperties(
                new CacheConfig.CacheProperties.L1(true, Duration.ofSeconds(60), null),
                new CacheConfig.CacheProperties.L2(true, Duration.ofSeconds(60), "memcached", null));
        assertThrows(IllegalArgumentException.class, () -> config.gatewayResponseCache(noDs, objectMapper, unknown));
    }

    private static final class InMemoryRedisOps implements RedisCacheProvider.RedisOperations {

        final Map<ByteKey, byte[]> store = new HashMap<>();
        final Map<ByteKey, Set<ByteKey>> sets = new HashMap<>();
        final AtomicBoolean closed = new AtomicBoolean(false);
        long lastPsetexMs;
        boolean failAll;

        @Override
        public byte[] get(byte[] key) {
            checkFail();
            return store.get(new ByteKey(key));
        }

        @Override
        public void psetex(byte[] key, long milliseconds, byte[] value) {
            checkFail();
            this.lastPsetexMs = milliseconds;
            store.put(new ByteKey(key), value.clone());
        }

        @Override
        public void sadd(byte[] key, byte[] member) {
            checkFail();
            sets.computeIfAbsent(new ByteKey(key), ignored -> new HashSet<>()).add(new ByteKey(member));
        }

        @Override
        public void pexpire(byte[] key, long milliseconds) {
            checkFail();
        }

        @Override
        public Set<byte[]> smembers(byte[] key) {
            checkFail();
            Set<ByteKey> found = sets.get(new ByteKey(key));
            if (found == null) {
                return Set.of();
            }
            Set<byte[]> out = new HashSet<>();
            for (ByteKey bk : found) {
                out.add(bk.bytes.clone());
            }
            return out;
        }

        @Override
        public void del(byte[]... keys) {
            checkFail();
            for (byte[] key : keys) {
                ByteKey bk = new ByteKey(key);
                store.remove(bk);
                sets.remove(bk);
            }
        }

        @Override
        public void close() {
            closed.set(true);
        }

        private void checkFail() {
            if (failAll) {
                throw new RuntimeException("simulated redis outage");
            }
        }
    }

    private static CacheKey keyOf(String label) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(label.getBytes(StandardCharsets.UTF_8));
            return CacheKey.from(hash);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record ByteKey(byte[] bytes) {

        private ByteKey {
            bytes = bytes.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ByteKey other && Arrays.equals(bytes, other.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }
    }
}
