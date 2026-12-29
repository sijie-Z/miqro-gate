package com.miqroera.miqrokey.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.miqroera.miqrokey.domain.cache.CacheKey;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L1 in-memory cache (Caffeine). Sits in front of the L2 provider; bounded by
 * byte weight ({@code miqrokey.cache.l1.max-bytes}, default 64 MiB) and
 * time-to-live ({@code miqrokey.cache.l1.ttl}, default 300s).
 *
 * <p>
 * The L1 only ever holds {@link CachedResponse} — never prompts, never model
 * content beyond the cached response bytes themselves. Keys include
 * {@code tenantId} explicitly so tenants cannot collide in memory, and project
 * invalidation evicts only that project's keys rather than wiping the whole L1.
 * </p>
 */
public final class CaffeineCacheProvider implements GatewayResponseCache, AutoCloseable {

    public static final long DEFAULT_MAX_WEIGHT_BYTES = 64L * 1024L * 1024L;

    private final GatewayResponseCache delegate;
    private final Cache<L1Key, L1Entry> cache;
    private final ConcurrentHashMap<ProjectScope, Set<L1Key>> projectIndex = new ConcurrentHashMap<>();

    public CaffeineCacheProvider(GatewayResponseCache delegate, Duration ttl) {
        this(delegate, ttl, DEFAULT_MAX_WEIGHT_BYTES);
    }

    public CaffeineCacheProvider(GatewayResponseCache delegate, Duration ttl, long maxWeightBytes) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        long effectiveMaxWeight = maxWeightBytes > 0L ? maxWeightBytes : DEFAULT_MAX_WEIGHT_BYTES;
        Duration effectiveTtl = ttl != null ? ttl : Duration.ofSeconds(300);
        this.cache = Caffeine.newBuilder().maximumWeight(effectiveMaxWeight)
                .weigher((L1Key k, L1Entry v) -> v.weightBytes()).expireAfterWrite(effectiveTtl).recordStats()
                .removalListener(this::onRemoval).build();
    }

    @Override
    public Optional<CachedResponse> getL1(UUID tenantId, CacheKey key) {
        if (tenantId == null || key == null) {
            return Optional.empty();
        }
        L1Entry hit = cache.getIfPresent(new L1Key(tenantId, key));
        return hit != null ? Optional.of(hit.response()) : Optional.empty();
    }

    @Override
    public Lookup getL2(UUID tenantId, UUID projectId, CacheKey key) {
        Lookup l2 = delegate.get(tenantId, key);
        if (l2.response().isPresent() && tenantId != null && key != null) {
            storeInL1(tenantId, projectId, key, l2.response().get());
        }
        return l2;
    }

    @Override
    public Lookup get(UUID tenantId, CacheKey key) {
        Optional<CachedResponse> l1 = getL1(tenantId, key);
        if (l1.isPresent()) {
            return new Lookup(l1, LookupLevel.L1_HIT);
        }
        return getL2(tenantId, null, key);
    }

    @Override
    public void put(CacheKey key, UUID tenantId, UUID virtualKeyId, UUID projectId, UUID productId, String modelId,
            CachedResponse response) {
        if (tenantId != null && key != null && response != null) {
            storeInL1(tenantId, projectId, key, response);
        }
        delegate.put(key, tenantId, virtualKeyId, projectId, productId, modelId, response);
    }

    @Override
    public void invalidateProject(UUID tenantId, UUID projectId) {
        if (tenantId != null) {
            if (projectId != null) {
                evictScope(new ProjectScope(tenantId, projectId));
            }
            // Any entry promoted via 2-arg get(tenantId, key) has null projectId; evict
            // those under this tenant too so promoted entries cannot outlive invalidation.
            evictScope(new ProjectScope(tenantId, null));
        }
        delegate.invalidateProject(tenantId, projectId);
    }

    @Override
    public void invalidateL1Project(UUID tenantId, UUID projectId) {
        if (tenantId == null) {
            return;
        }
        if (projectId != null) {
            evictScope(new ProjectScope(tenantId, projectId));
        }
        evictScope(new ProjectScope(tenantId, null));
    }

    @Override
    public long l1Size() {
        return cache.estimatedSize();
    }

    @Override
    public long l1WeightBytes() {
        return cache.policy().eviction().map(eviction -> eviction.weightedSize().orElse(0L)).orElse(0L);
    }

    @Override
    public long l1EvictionCount() {
        return cache.stats().evictionCount();
    }

    @Override
    public void close() throws Exception {
        if (delegate instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    void cleanUp() {
        cache.cleanUp();
    }

    int indexedScopeCount() {
        return projectIndex.size();
    }

    static int estimateWeight(CachedResponse response) {
        long weight = 256L + response.bodyLength();
        if (response.contentType() != null) {
            weight += response.contentType().length();
        }
        if (response.headers() != null) {
            for (Map.Entry<String, List<String>> entry : response.headers().entrySet()) {
                if (entry.getKey() != null) {
                    weight += entry.getKey().length();
                }
                if (entry.getValue() != null) {
                    for (String value : entry.getValue()) {
                        if (value != null) {
                            weight += value.length();
                        }
                    }
                }
            }
        }
        if (weight < 1L) {
            return 1;
        }
        return weight > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) weight;
    }

    private void storeInL1(UUID tenantId, UUID projectId, CacheKey key, CachedResponse response) {
        L1Key l1Key = new L1Key(tenantId, key);
        ProjectScope scope = new ProjectScope(tenantId, projectId);
        L1Entry entry = new L1Entry(scope, response, estimateWeight(response));
        index(scope, l1Key);
        L1Entry previous = cache.asMap().put(l1Key, entry);
        if (previous != null && !previous.scope().equals(scope)) {
            unindex(previous.scope(), l1Key);
        }
    }

    private void evictScope(ProjectScope scope) {
        Set<L1Key> keys = projectIndex.get(scope);
        if (keys == null || keys.isEmpty()) {
            return;
        }
        List<L1Key> snapshot = List.copyOf(keys);
        cache.invalidateAll(snapshot);
        projectIndex.computeIfPresent(scope, (s, set) -> {
            for (L1Key key : snapshot) {
                L1Entry current = cache.asMap().get(key);
                if (current == null || !s.equals(current.scope())) {
                    set.remove(key);
                }
            }
            return set.isEmpty() ? null : set;
        });
    }

    private void onRemoval(L1Key key, L1Entry value, RemovalCause cause) {
        if (key == null || value == null || cause == RemovalCause.REPLACED) {
            return;
        }
        L1Entry current = cache.asMap().get(key);
        if (current == null || !value.scope().equals(current.scope())) {
            unindex(value.scope(), key);
        }
    }

    private void index(ProjectScope scope, L1Key key) {
        projectIndex.compute(scope, (s, existing) -> {
            Set<L1Key> target = existing != null ? existing : ConcurrentHashMap.newKeySet();
            target.add(key);
            return target;
        });
    }

    private void unindex(ProjectScope scope, L1Key key) {
        projectIndex.computeIfPresent(scope, (s, existing) -> {
            existing.remove(key);
            return existing.isEmpty() ? null : existing;
        });
    }

    private record L1Key(UUID tenantId, CacheKey key) {
    }

    private record ProjectScope(UUID tenantId, UUID projectId) {
    }

    private record L1Entry(ProjectScope scope, CachedResponse response, int weightBytes) {
    }
}
