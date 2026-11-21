package com.miqroera.miqrokey.gateway.proxy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Shared timestamp policy for {@code cache_hit_event} rows. */
final class CacheHitTimestamp {

    private CacheHitTimestamp() {
    }

    /**
     * The unique index {@code uq_cache_hit_event_dedup} folds hits per second, so
     * publish timestamps at whole-second precision; sub-second precision silently
     * turns that index into per-nanosecond dedup and contradicts the documented
     * "one record per second" contract.
     */
    static Instant truncatedToSecond(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS);
    }
}
