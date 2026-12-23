package com.miqroera.miqrokey.gateway.observability;

import com.miqroera.miqrokey.cache.GatewayResponseCache;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Zero-label Micrometer metrics for gateway L1 response cache capacity and
 * eviction pressure (no tenant/project/key/model tags per
 * configuration-reference §8 high-cardinality rule).
 */
@Component
public final class GatewayCacheMetrics {

    public GatewayCacheMetrics(GatewayResponseCache responseCache, MeterRegistry registry) {
        Gauge.builder("miqrokey_gateway_cache_l1_entries", responseCache, GatewayResponseCache::l1Size)
                .description("Approximate number of entries in gateway L1 response cache").register(registry);
        Gauge.builder("miqrokey_gateway_cache_l1_bytes", responseCache, GatewayResponseCache::l1WeightBytes)
                .description("Estimated weighted bytes held by gateway L1 response cache").baseUnit("bytes")
                .register(registry);
        FunctionCounter
                .builder("miqrokey_gateway_cache_l1_evictions", responseCache, GatewayResponseCache::l1EvictionCount)
                .description("Cumulative evictions in gateway L1 response cache").register(registry);
    }
}
