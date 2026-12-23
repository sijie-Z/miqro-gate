package com.miqroera.miqrokey.cache;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

/**
 * Cache subsystem wiring. Activated by {@code miqrokey.cache.enabled=true}
 * (DISABLED by default — ADR-0009).
 *
 * <p>
 * Levels: {@code miqrokey.cache.l1.enabled} (default true),
 * {@code miqrokey.cache.l1.max-bytes} (default 64MB), and
 * {@code miqrokey.cache.l2.enabled} (default true). L2 additionally requires
 * the gateway database mode ({@code miqrokey.gateway.persistence.enabled});
 * when L2 is unavailable, L1 runs standalone over a null-object delegate.
 * </p>
 */
@Configuration
@ConditionalOnProperty(prefix = "miqrokey.cache", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(CacheConfig.CacheProperties.class)
public class CacheConfig {

    @ConfigurationProperties(prefix = "miqrokey.cache")
    public record CacheProperties(L1 l1, L2 l2) {

        public CacheProperties {
            l1 = l1 != null ? l1 : new L1(true, Duration.ofSeconds(300), DataSize.ofMegabytes(64));
            l2 = l2 != null ? l2 : new L2(true, Duration.ofSeconds(300));
        }

        public record L1(@DefaultValue("true") boolean enabled, @DefaultValue("300s") Duration ttl,
                @DefaultValue("64MB") DataSize maxBytes) {

            public L1 {
                ttl = ttl != null ? ttl : Duration.ofSeconds(300);
                maxBytes = (maxBytes != null && maxBytes.toBytes() > 0) ? maxBytes : DataSize.ofMegabytes(64);
            }
        }

        public record L2(@DefaultValue("true") boolean enabled, @DefaultValue("300s") Duration ttl) {

            public L2 {
                ttl = ttl != null ? ttl : Duration.ofSeconds(300);
            }
        }
    }

    @Bean
    public GatewayResponseCache gatewayResponseCache(ObjectProvider<javax.sql.DataSource> dataSource,
            tools.jackson.databind.ObjectMapper objectMapper, CacheProperties props) {
        PostgresCacheProvider l2 = null;
        if (props.l2().enabled() && dataSource.getIfAvailable() != null) {
            l2 = new PostgresCacheProvider(new NamedParameterJdbcTemplate(dataSource.getIfAvailable()), objectMapper,
                    props.l2().ttl());
        }
        GatewayResponseCache delegate = l2 != null ? l2 : new NoopCacheProvider();
        if (props.l1().enabled()) {
            return new CaffeineCacheProvider(delegate, props.l1().ttl(), props.l1().maxBytes().toBytes());
        }
        return delegate;
    }
}
