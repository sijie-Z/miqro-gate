package com.miqroera.miqrokey.cache;

import com.miqroera.miqrokey.domain.cache.CacheKey;

import java.util.Optional;
import java.util.UUID;

/**
 * Two-level response cache. The gateway reads through L1 (in-memory) then L2
 * (PostgreSQL); a hit at any level is replayed byte-identically. Both levels
 * are tenant-scoped: the cache key is only unique within a tenant.
 *
 * <p>
 * The cache is DISABLED by default (ADR-0009): it is only engaged for virtual
 * keys with {@code cachePolicy=ENABLED} AND an explicit opt-in request header,
 * and only when the gateway's cache subsystem is enabled.
 * </p>
 */
public interface GatewayResponseCache {

    /** Outcome of a cache lookup. */
    enum LookupLevel {
        L1_HIT, L2_HIT, MISS
    }

    /** Lookup result carrying the level so callers can record hit events. */
    record Lookup(Optional<CachedResponse> response, LookupLevel level) {

        public static Lookup miss() {
            return new Lookup(Optional.empty(), LookupLevel.MISS);
        }
    }

    /**
     * Looks up a cached response (L1 first, then L2).
     *
     * @param tenantId
     *            owning tenant
     * @param key
     *            normalized request digest
     * @return the cached response if present and not expired
     */
    Lookup get(UUID tenantId, CacheKey key);

    /**
     * Pure in-memory, non-blocking L1 lookup safe to execute directly on a Reactor
     * event loop. Only true in-memory caches override this; blocking providers and
     * custom delegates inherit the empty default and fall through to
     * {@link #getL2(UUID, UUID, CacheKey)} on the dedicated cache-io scheduler.
     */
    default Optional<CachedResponse> getL1(UUID tenantId, CacheKey key) {
        return Optional.empty();
    }

    /**
     * Blocking L2 lookup (must execute off the Reactor event loop). Carries
     * {@code projectId} when known so L2 hits promoted into L1 stay indexed for
     * project-scoped invalidation.
     */
    default Lookup getL2(UUID tenantId, UUID projectId, CacheKey key) {
        return get(tenantId, key);
    }

    /**
     * Blocking L2 lookup when callers do not supply a project identifier.
     */
    default Lookup getL2(UUID tenantId, CacheKey key) {
        return getL2(tenantId, null, key);
    }

    /**
     * Stores a response. Updates hit counters on existing entries (L2) and
     * refreshes L1.
     */
    void put(CacheKey key, UUID tenantId, UUID virtualKeyId, UUID projectId, UUID productId, String modelId,
            CachedResponse response);

    /**
     * Removes all cached entries of a project across L1 and L2 (admin operation,
     * audited on the control plane).
     */
    void invalidateProject(UUID tenantId, UUID projectId);

    /**
     * Evicts only in-memory L1 entries for the given tenant/project without
     * touching persistent L2 storage (used by cross-replica PostgreSQL
     * {@code LISTEN/NOTIFY} invalidation).
     */
    default void invalidateL1Project(UUID tenantId, UUID projectId) {
        invalidateProject(tenantId, projectId);
    }

    /**
     * Reports the current in-memory entry count (metrics).
     */
    long l1Size();

    /**
     * Reports the current weighted byte size held by L1 (metrics).
     */
    default long l1WeightBytes() {
        return 0L;
    }

    /**
     * Reports cumulative L1 evictions recorded by the in-memory store (metrics).
     */
    default long l1EvictionCount() {
        return 0L;
    }
}
