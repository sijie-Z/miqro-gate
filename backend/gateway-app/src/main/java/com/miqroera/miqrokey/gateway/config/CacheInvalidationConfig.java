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
            PersistenceProperties persistence, GatewayResponseCache responseCache) {
        if (persistence.url() == null) {
            throw new IllegalStateException("miqrokey.gateway.persistence.enabled=true requires "
                    + "miqrokey.gateway.persistence.url (e.g. jdbc:postgresql://localhost:5432/miqrokey)");
        }
        return new CacheInvalidationListener(properties.notifyChannel(),
                () -> DriverManager.getConnection(persistence.url(), persistence.username(), persistence.password()),
                responseCache::invalidateL1Project);
    }
}
