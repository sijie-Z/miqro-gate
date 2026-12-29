package com.miqroera.miqrokey.gateway.config;

import com.miqroera.miqrokey.cache.GatewayResponseCache;
import com.miqroera.miqrokey.route.PersistenceProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.sql.DriverManager;

/**
 * Wiring for cross-replica PostgreSQL {@code LISTEN/NOTIFY} L1 cache
 * invalidation (ADR-0031 D7a). Active only when BOTH database persistence and
 * gateway caching are enabled (default OFF).
 */
@Configuration
@ConditionalOnProperty(prefix = "miqrokey.cache", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({PersistenceProperties.class, CacheInvalidationConfig.CacheInvalidationProperties.class})
public class CacheInvalidationConfig {

    @ConfigurationProperties(prefix = "miqrokey.cache.invalidation")
    public record CacheInvalidationProperties(String notifyChannel) {

        public CacheInvalidationProperties {
            notifyChannel = notifyChannel == null || notifyChannel.isBlank()
                    ? "miqrokey_cache_invalidate"
                    : notifyChannel;
        }
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "miqrokey.gateway.persistence", name = "enabled", havingValue = "true")
    public CacheInvalidationListener cacheInvalidationListener(CacheInvalidationProperties properties,
            PersistenceProperties persistence, GatewayResponseCache responseCache,
            @org.springframework.beans.factory.annotation.Value("${miqrokey.cache.l2.provider:postgres}") String l2Provider) {
        if (persistence.url() == null) {
            throw new IllegalStateException("miqrokey.gateway.persistence.enabled=true requires "
                    + "miqrokey.gateway.persistence.url (e.g. jdbc:postgresql://localhost:5432/miqrokey)");
        }
        // When L2 is PostgreSQL, control-plane already expired cache_entry rows in PG
        // so gateway only evicts local L1. When L2 is Redis (ADR-0031 D7b), control
        // plane holds no Redis dependency, so gateway evicts local L1 + idempotently
        // deletes the project's Redis L2 keys.
        boolean redisL2 = com.miqroera.miqrokey.cache.CacheConfig.L2_PROVIDER_REDIS
                .equalsIgnoreCase(l2Provider == null ? "" : l2Provider.trim());
        java.util.function.BiConsumer<java.util.UUID, java.util.UUID> handler = redisL2
                ? responseCache::invalidateProject
                : responseCache::invalidateL1Project;
        return new CacheInvalidationListener(properties.notifyChannel(),
                () -> DriverManager.getConnection(persistence.url(), persistence.username(), persistence.password()),
                handler);
    }
}
