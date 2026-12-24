package com.miqroera.miqrokey.cache;

import com.miqroera.miqrokey.domain.cache.CacheKey;
import com.miqroera.miqrokey.domain.usage.TokenBucket;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CaffeineCacheProviderTest {

    private static CacheKey key(String seed) {
        try {
            return CacheKey.from(MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static CachedResponse response(String payload) {
        return new CachedResponse(200, "application/json", Map.of("content-type", List.of("application/json")),
                payload.getBytes(StandardCharsets.UTF_8), new TokenBucket(10L, 20L, null, null, 10L, 20L, 30L, null),
                true);
    }

    @Test
    void l1FastPathBypassesDelegateAndL2PromotionPopulatesL1() {
        UUID tenant = UUID.randomUUID();
        UUID vk = UUID.randomUUID();
        UUID project = UUID.randomUUID();
        UUID product = UUID.randomUUID();
        CacheKey directKey = key("direct");
        CacheKey promotedKey = key("promoted");

        AtomicInteger delegateGets = new AtomicInteger();
        Map<CacheKey, CachedResponse> l2Store = new ConcurrentHashMap<>();
        l2Store.put(promotedKey, response("from-l2"));

        GatewayResponseCache delegate = new GatewayResponseCache() {
            @Override
            public Lookup get(UUID t, CacheKey k) {
                delegateGets.incrementAndGet();
                CachedResponse r = l2Store.get(k);
                return r != null ? new Lookup(Optional.of(r), LookupLevel.L2_HIT) : Lookup.miss();
            }

            @Override
            public void put(CacheKey k, UUID t, UUID v, UUID p, UUID prod, String modelId, CachedResponse r) {
                l2Store.put(k, r);
            }

            @Override
            public void invalidateProject(UUID t, UUID p) {
                // no-op
            }

            @Override
            public long l1Size() {
                return 0;
            }
        };

        CaffeineCacheProvider provider = new CaffeineCacheProvider(delegate, Duration.ofMinutes(5));
        provider.put(directKey, tenant, vk, project, product, "model-a", response("from-put"));

        assertTrue(provider.getL1(tenant, directKey).isPresent());
        assertEquals(0, delegateGets.get());

        // Promoted key is not in L1 yet, so getL1 misses without touching delegate.
        assertTrue(provider.getL1(tenant, promotedKey).isEmpty());
        assertEquals(0, delegateGets.get());

        // getL2 fetches from delegate once and promotes into L1.
        GatewayResponseCache.Lookup l2Lookup = provider.getL2(tenant, project, promotedKey);
        assertEquals(GatewayResponseCache.LookupLevel.L2_HIT, l2Lookup.level());
        assertEquals(1, delegateGets.get());

        Optional<CachedResponse> l1AfterPromote = provider.getL1(tenant, promotedKey);
        assertTrue(l1AfterPromote.isPresent());
        assertArrayEquals("from-l2".getBytes(StandardCharsets.UTF_8), l1AfterPromote.get().body());
        assertEquals(1, delegateGets.get());
    }

    @Test
    void tenantIsolationPreventsCrossTenantL1Collision() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID projectA = UUID.randomUUID();
        UUID projectB = UUID.randomUUID();
        CacheKey sharedDigest = key("identical-prompt");

        CaffeineCacheProvider provider = new CaffeineCacheProvider(new NoopCacheProvider(), Duration.ofMinutes(5));
        provider.put(sharedDigest, tenantA, UUID.randomUUID(), projectA, UUID.randomUUID(), "m",
                response("tenant-a-reply"));
        provider.put(sharedDigest, tenantB, UUID.randomUUID(), projectB, UUID.randomUUID(), "m",
                response("tenant-b-reply"));

        assertEquals("tenant-a-reply",
                new String(provider.getL1(tenantA, sharedDigest).orElseThrow().body(), StandardCharsets.UTF_8));
        assertEquals("tenant-b-reply",
                new String(provider.getL1(tenantB, sharedDigest).orElseThrow().body(), StandardCharsets.UTF_8));
    }

    @Test
    void byteWeightedCapacityEvictsExcessEntriesAndCleansProjectIndex() {
        UUID tenant = UUID.randomUUID();
        UUID vk = UUID.randomUUID();
        UUID product = UUID.randomUUID();

        long maxBytes = 2048L;
        CaffeineCacheProvider provider = new CaffeineCacheProvider(new NoopCacheProvider(), Duration.ofMinutes(5),
                maxBytes);

        // Each entry is ~1000 bytes + 256 overhead + header weight (> 1280 bytes),
        // so inserting 5 distinct projects forces weight-based eviction down <= 2048.
        String payload = "x".repeat(1000);
        for (int i = 0; i < 5; i++) {
            provider.put(key("weight-" + i), tenant, vk, UUID.randomUUID(), product, "m", response(payload));
        }
        provider.cleanUp();

        assertTrue(provider.l1WeightBytes() <= maxBytes,
                "Expected L1 weighted size <= " + maxBytes + ", got " + provider.l1WeightBytes());
        assertTrue(provider.l1EvictionCount() > 0, "Expected at least one weight-based eviction");
        assertTrue(provider.indexedScopeCount() < 5,
                "Expected evicted projects to be removed from projectIndex, got " + provider.indexedScopeCount());
    }

    @Test
    void invalidateProjectEvictsOnlyTargetProjectAcrossTenantsAndPromotions() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID projectA1 = UUID.randomUUID();
        UUID projectA2 = UUID.randomUUID();
        UUID projectB1 = UUID.randomUUID();
        UUID product = UUID.randomUUID();
        UUID vk = UUID.randomUUID();

        CacheKey keyA1 = key("a1");
        CacheKey keyA2Promoted = key("a2-promoted");
        CacheKey keyB1 = key("b1");

        AtomicInteger l2Invalidations = new AtomicInteger();
        GatewayResponseCache delegate = new GatewayResponseCache() {
            @Override
            public Lookup get(UUID tenantId, CacheKey key) {
                if (tenantA.equals(tenantId) && keyA2Promoted.equals(key)) {
                    return new Lookup(Optional.of(response("a2-reply")), LookupLevel.L2_HIT);
                }
                return Lookup.miss();
            }

            @Override
            public void put(CacheKey key, UUID tenantId, UUID virtualKeyId, UUID projectId, UUID productId,
                    String modelId, CachedResponse response) {
                // no-op
            }

            @Override
            public void invalidateProject(UUID tenantId, UUID projectId) {
                l2Invalidations.incrementAndGet();
            }

            @Override
            public long l1Size() {
                return 0;
            }
        };

        CaffeineCacheProvider provider = new CaffeineCacheProvider(delegate, Duration.ofMinutes(5));
        provider.put(keyA1, tenantA, vk, projectA1, product, "m", response("a1-reply"));
        provider.put(keyB1, tenantB, vk, projectB1, product, "m", response("b1-reply"));
        assertEquals(GatewayResponseCache.LookupLevel.L2_HIT,
                provider.getL2(tenantA, projectA2, keyA2Promoted).level());

        provider.invalidateProject(tenantA, projectA1);
        provider.cleanUp();

        assertEquals(1, l2Invalidations.get());
        assertTrue(provider.getL1(tenantA, keyA1).isEmpty(), "Target project key must be evicted from L1");
        assertTrue(provider.getL1(tenantA, keyA2Promoted).isPresent(),
                "Sibling project L2-promoted key in same tenant must survive project invalidation");
        assertTrue(provider.getL1(tenantB, keyB1).isPresent(), "Other tenant key must survive project invalidation");
    }
}
