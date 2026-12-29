package com.miqroera.miqrokey.gateway.config;

import com.miqroera.miqrokey.cache.CacheConfig;
import com.miqroera.miqrokey.cache.CaffeineCacheProvider;
import com.miqroera.miqrokey.cache.GatewayResponseCache;
import com.miqroera.miqrokey.cache.NoopCacheProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CacheConfig nested property binding")
class CacheConfigBindingTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ObjectMapper.class, ObjectMapper::new).withUserConfiguration(CacheConfig.class);

    @Test
    @DisplayName("binds defaults when only miqrokey.cache.enabled=true is set")
    void bindsNestedDefaults() {
        runner.withPropertyValues("miqrokey.cache.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(CacheConfig.CacheProperties.class);
            CacheConfig.CacheProperties props = context.getBean(CacheConfig.CacheProperties.class);
            assertThat(props.l1().enabled()).isTrue();
            assertThat(props.l1().ttl()).isEqualTo(Duration.ofSeconds(300));
            assertThat(props.l1().maxBytes()).isEqualTo(DataSize.ofMegabytes(64));
            assertThat(props.l2().enabled()).isTrue();
            assertThat(props.l2().ttl()).isEqualTo(Duration.ofSeconds(300));
            assertThat(context.getBean(GatewayResponseCache.class)).isInstanceOf(CaffeineCacheProvider.class);
        });
    }

    @Test
    @DisplayName("binds partial nested overrides without resetting sibling defaults")
    void bindsPartialNestedOverrides() {
        runner.withPropertyValues("miqrokey.cache.enabled=true", "miqrokey.cache.l1.max-bytes=16MB").run(context -> {
            CacheConfig.CacheProperties props = context.getBean(CacheConfig.CacheProperties.class);
            assertThat(props.l1().enabled()).isTrue();
            assertThat(props.l1().ttl()).isEqualTo(Duration.ofSeconds(300));
            assertThat(props.l1().maxBytes()).isEqualTo(DataSize.ofMegabytes(16));
            assertThat(props.l2().enabled()).isTrue();
            assertThat(props.l2().ttl()).isEqualTo(Duration.ofSeconds(300));
        });
    }

    @Test
    @DisplayName("binds full nested overrides and falls back to Noop when L1 and DataSource are disabled")
    void bindsFullNestedOverrides() {
        runner.withPropertyValues("miqrokey.cache.enabled=true", "miqrokey.cache.l1.enabled=false",
                "miqrokey.cache.l1.ttl=10s", "miqrokey.cache.l1.max-bytes=8MB", "miqrokey.cache.l2.enabled=false",
                "miqrokey.cache.l2.ttl=60s").run(context -> {
                    CacheConfig.CacheProperties props = context.getBean(CacheConfig.CacheProperties.class);
                    assertThat(props.l1().enabled()).isFalse();
                    assertThat(props.l1().ttl()).isEqualTo(Duration.ofSeconds(10));
                    assertThat(props.l1().maxBytes()).isEqualTo(DataSize.ofMegabytes(8));
                    assertThat(props.l2().enabled()).isFalse();
                    assertThat(props.l2().ttl()).isEqualTo(Duration.ofSeconds(60));
                    assertThat(props.l2().provider()).isEqualTo("postgres");
                    assertThat(context.getBean(GatewayResponseCache.class)).isInstanceOf(NoopCacheProvider.class);
                });
    }

    @Test
    @DisplayName("binds nested redis L2 properties without connecting when L2 is disabled")
    void bindsNestedRedisProperties() {
        runner.withPropertyValues("miqrokey.cache.enabled=true", "miqrokey.cache.l2.enabled=false",
                "miqrokey.cache.l2.provider=redis", "miqrokey.cache.l2.redis.uri=redis://valkey:6379",
                "miqrokey.cache.l2.redis.key-prefix=custom:cache", "miqrokey.cache.l2.redis.command-timeout=5s")
                .run(context -> {
                    CacheConfig.CacheProperties props = context.getBean(CacheConfig.CacheProperties.class);
                    assertThat(props.l2().provider()).isEqualTo("redis");
                    assertThat(props.l2().redis().uri()).isEqualTo("redis://valkey:6379");
                    assertThat(props.l2().redis().keyPrefix()).isEqualTo("custom:cache");
                    assertThat(props.l2().redis().commandTimeout()).isEqualTo(Duration.ofSeconds(5));
                });
    }
}
