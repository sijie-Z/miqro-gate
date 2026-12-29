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
 * {@code miqrokey.cache.l2.enabled} (default true). L2 defaults to PostgreSQL
 * ({@code miqrokey.cache.l2.provider=postgres}, ADR-0005 zero-middleware
 * default) and optionally supports Redis / Valkey
 * ({@code miqrokey.cache.l2.provider=redis}, ADR-0031 D7b). When L2 is
 * unavailable, L1 runs standalone over a null-object delegate.
 * </p>
 */
@Configuration
@ConditionalOnProperty(prefix = "miqrokey.cache", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(CacheConfig.CacheProperties.class)
public class CacheConfig {

    public static final String L2_PROVIDER_POSTGRES = "postgres";
    public static final String L2_PROVIDER_REDIS = "redis";

    @ConfigurationProperties(prefix = "miqrokey.cache")
    public record CacheProperties(L1 l1, L2 l2) {

        public CacheProperties {
            l1 = l1 != null ? l1 : new L1(true, Duration.ofSeconds(300), DataSize.ofMegabytes(64));
            l2 = l2 != null ? l2 : new L2(true, Duration.ofSeconds(300), L2_PROVIDER_POSTGRES, Redis.defaults());
        }

        public record L1(@DefaultValue("true") boolean enabled, @DefaultValue("300s") Duration ttl,
                @DefaultValue("64MB") DataSize maxBytes) {

            public L1 {
                ttl = ttl != null ? ttl : Duration.ofSeconds(300);
                maxBytes = (maxBytes != null && maxBytes.toBytes() > 0) ? maxBytes : DataSize.ofMegabytes(64);
            }
        }

        public record L2(@DefaultValue("true") boolean enabled, @DefaultValue("300s") Duration ttl,
                @DefaultValue("postgres") String provider, Redis redis) {

            /** Backwards-compatible constructor for pre-D7b callers and tests. */
            public L2(boolean enabled, Duration ttl) {
                this(enabled, ttl, L2_PROVIDER_POSTGRES, Redis.defaults());
            }

            public L2 {
                ttl = ttl != null ? ttl : Duration.ofSeconds(300);
                provider = (provider == null || provider.isBlank())
                        ? L2_PROVIDER_POSTGRES
                        : provider.trim().toLowerCase(java.util.Locale.ROOT);
                redis = redis != null ? redis : Redis.defaults();
            }
        }

        public record Redis(String uri, @DefaultValue("miqrokey:cache") String keyPrefix,
                @DefaultValue("2s") Duration commandTimeout) {

            public Redis {
                keyPrefix = (keyPrefix == null || keyPrefix.isBlank())
                        ? RedisCacheProvider.DEFAULT_KEY_PREFIX
                        : keyPrefix.trim();
                commandTimeout = (commandTimeout != null && !commandTimeout.isZero() && !commandTimeout.isNegative())
                        ? commandTimeout
                        : RedisCacheProvider.DEFAULT_COMMAND_TIMEOUT;
            }

            static Redis defaults() {
                return new Redis(null, RedisCacheProvider.DEFAULT_KEY_PREFIX,
                        RedisCacheProvider.DEFAULT_COMMAND_TIMEOUT);
            }
        }
    }

    @Bean
    public GatewayResponseCache gatewayResponseCache(ObjectProvider<javax.sql.DataSource> dataSource,
            tools.jackson.databind.ObjectMapper objectMapper, CacheProperties props) {
        GatewayResponseCache l2 = null;
        if (props.l2().enabled()) {
            String provider = props.l2().provider();
            if (L2_PROVIDER_POSTGRES.equals(provider)) {
                if (dataSource.getIfAvailable() != null) {
                    l2 = new PostgresCacheProvider(new NamedParameterJdbcTemplate(dataSource.getIfAvailable()),
                            objectMapper, props.l2().ttl());
                }
            } else if (L2_PROVIDER_REDIS.equals(provider)) {
                CacheProperties.Redis redis = props.l2().redis();
                l2 = RedisCacheProvider.connect(redis.uri(), redis.keyPrefix(), props.l2().ttl(),
                        redis.commandTimeout(), objectMapper);
            } else {
                throw new IllegalArgumentException(
                        "Unsupported miqrokey.cache.l2.provider '" + provider + "' (expected 'postgres' or 'redis')");
            }
        }
        GatewayResponseCache delegate = l2 != null ? l2 : new NoopCacheProvider();
        if (props.l1().enabled()) {
            return new CaffeineCacheProvider(delegate, props.l1().ttl(), props.l1().maxBytes().toBytes());
        }
        return delegate;
    }
}
