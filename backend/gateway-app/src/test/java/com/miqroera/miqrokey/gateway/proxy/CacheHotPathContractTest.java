package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.cache.CachedResponse;
import com.miqroera.miqrokey.cache.CaffeineCacheProvider;
import com.miqroera.miqrokey.cache.GatewayResponseCache;
import com.miqroera.miqrokey.domain.cache.CacheKey;
import com.miqroera.miqrokey.domain.usage.TokenBucket;
import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.ChatFixtures;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract test verifying Phase 1A cache hot-path guarantees:
 * <ul>
 * <li>L1 hits run directly on the Reactor thread via {@code getL1} without
 * calling the L2 delegate or hopping schedulers.</li>
 * <li>L1 misses run blocking L2 {@code getL2} reads and async {@code put} fills
 * on the dedicated {@code cache-io} scheduler (never {@code credential-decrypt}
 * and never the Reactor event loop).</li>
 * <li>L2 hits promote into L1 so the following request replays as L1.</li>
 * <li>Zero-label L1 Micrometer gauges/counters report entry and byte
 * weight.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=false", "miqrokey.crypto.enabled=false", "miqrokey.cache.enabled=true",
        "miqrokey.cache.l1.max-bytes=4MB", "spring.main.web-application-type=reactive"})
@AutoConfigureWebTestClient
@Import({GatewayAuthTestConfig.class, CacheHotPathContractTest.ProbeCacheConfig.class})
@DisplayName("Cache hot-path L1/L2 separation and cache-io isolation")
class CacheHotPathContractTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeCacheConfig {

        static final Set<String> GET_THREADS = ConcurrentHashMap.newKeySet();
        static final Set<String> PUT_THREADS = ConcurrentHashMap.newKeySet();
        static final AtomicInteger L2_GET_COUNT = new AtomicInteger();
        static final AtomicInteger L2_PUT_COUNT = new AtomicInteger();
        static final AtomicReference<CachedResponse> CANNED_L2_RESPONSE = new AtomicReference<>();

        @Bean
        @Primary
        GatewayResponseCache probeResponseCache() {
            GatewayResponseCache l2Probe = new GatewayResponseCache() {

                @Override
                public Lookup get(UUID tenantId, CacheKey key) {
                    GET_THREADS.add(Thread.currentThread().getName());
                    L2_GET_COUNT.incrementAndGet();
                    CachedResponse seeded = CANNED_L2_RESPONSE.get();
                    if (seeded != null) {
                        return new Lookup(Optional.of(seeded), LookupLevel.L2_HIT);
                    }
                    return Lookup.miss();
                }

                @Override
                public void put(CacheKey key, UUID tenantId, UUID virtualKeyId, UUID projectId, UUID productId,
                        String modelId, CachedResponse response) {
                    PUT_THREADS.add(Thread.currentThread().getName());
                    L2_PUT_COUNT.incrementAndGet();
                }

                @Override
                public void invalidateProject(UUID tenantId, UUID projectId) {
                    // no-op
                }

                @Override
                public long l1Size() {
                    return 0;
                }
            };
            return new CaffeineCacheProvider(l2Probe, Duration.ofMinutes(5), 4L * 1024 * 1024);
        }
    }

    private static final AnthropicMockProvider mockProvider = new AnthropicMockProvider();

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void configureUpstream(DynamicPropertyRegistry registry) {
        registry.add("miqrokey.gateway.upstream.url", mockProvider::getBaseUrl);
    }

    @AfterAll
    static void stopMockProvider() {
        mockProvider.close();
    }

    @AfterEach
    void resetState() {
        mockProvider.reset();
        ProbeCacheConfig.GET_THREADS.clear();
        ProbeCacheConfig.PUT_THREADS.clear();
        ProbeCacheConfig.L2_GET_COUNT.set(0);
        ProbeCacheConfig.L2_PUT_COUNT.set(0);
        ProbeCacheConfig.CANNED_L2_RESPONSE.set(null);
    }

    @Test
    @DisplayName("L2 I/O uses dedicated cache-io scheduler and subsequent L1 hit bypasses L2 completely")
    void l2RunsOnCacheIoSchedulerAndL1HitBypassesL2() throws Exception {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body(ChatFixtures.RESPONSE_BASIC).build());
        String payload = """
                {"model":"gpt-4o-mini","messages":[{"role":"user","content":"cache-io isolation probe 1579"}]}""";

        // 1st request: L1 miss -> L2 lookup on cache-io -> upstream -> async put on
        // cache-io.
        webTestClient.post().uri("/v1/chat/completions").header(CacheEligibility.CACHEABLE_HEADER, "1")
                .bodyValue(payload).exchange().expectStatus().isOk().expectHeader()
                .valueEquals(SseReplayEngine.X_MIQROKEY_CACHE, "miss");

        awaitPutCount(1);
        assertThat(ProbeCacheConfig.L2_GET_COUNT.get()).isEqualTo(1);
        assertThat(ProbeCacheConfig.L2_PUT_COUNT.get()).isEqualTo(1);
        assertThat(ProbeCacheConfig.GET_THREADS)
                .allSatisfy(name -> assertThat(name).startsWith("cache-io-").doesNotContain("credential-decrypt"));
        assertThat(ProbeCacheConfig.PUT_THREADS)
                .allSatisfy(name -> assertThat(name).startsWith("cache-io-").doesNotContain("credential-decrypt"));
        assertThat(mockProvider.getCapturedRequests()).hasSize(1);

        // 2nd request: L1 hit directly on Reactor thread, zero extra L2 reads or
        // upstream calls.
        webTestClient.post().uri("/v1/chat/completions").header(CacheEligibility.CACHEABLE_HEADER, "1")
                .bodyValue(payload).exchange().expectStatus().isOk().expectHeader()
                .valueEquals(SseReplayEngine.X_MIQROKEY_CACHE, "L1");

        assertThat(ProbeCacheConfig.L2_GET_COUNT.get()).isEqualTo(1);
        assertThat(mockProvider.getCapturedRequests()).hasSize(1);

        // Zero-label L1 metrics report populated cache state.
        Gauge entriesGauge = meterRegistry.find("miqrokey_gateway_cache_l1_entries").gauge();
        Gauge bytesGauge = meterRegistry.find("miqrokey_gateway_cache_l1_bytes").gauge();
        FunctionCounter evictionsCounter = meterRegistry.find("miqrokey_gateway_cache_l1_evictions").functionCounter();
        assertThat(entriesGauge).isNotNull();
        assertThat(entriesGauge.getId().getTags()).isEmpty();
        assertThat(entriesGauge.value()).isGreaterThanOrEqualTo(1.0);
        assertThat(bytesGauge).isNotNull();
        assertThat(bytesGauge.getId().getTags()).isEmpty();
        assertThat(bytesGauge.value()).isGreaterThan(0.0);
        assertThat(evictionsCounter).isNotNull();
        assertThat(evictionsCounter.getId().getTags()).isEmpty();
    }

    @Test
    @DisplayName("L2 hit on cache-io promotes entry to L1 so next request hits L1 without L2 I/O")
    void l2HitPromotesToL1() {
        ProbeCacheConfig.CANNED_L2_RESPONSE
                .set(new CachedResponse(200, "application/json", Map.of("content-type", List.of("application/json")),
                        ChatFixtures.RESPONSE_BASIC.getBytes(StandardCharsets.UTF_8),
                        new TokenBucket(5L, 6L, null, null, 5L, 6L, 11L, null), true));
        String payload = """
                {"model":"gpt-4o-mini","messages":[{"role":"user","content":"l2 promotion probe 1579"}]}""";

        webTestClient.post().uri("/v1/chat/completions").header(CacheEligibility.CACHEABLE_HEADER, "1")
                .bodyValue(payload).exchange().expectStatus().isOk().expectHeader()
                .valueEquals(SseReplayEngine.X_MIQROKEY_CACHE, "L2");
        assertThat(ProbeCacheConfig.L2_GET_COUNT.get()).isEqualTo(1);
        assertThat(mockProvider.getCapturedRequests()).isEmpty();

        // Next identical request hits promoted L1 without touching L2 delegate again.
        webTestClient.post().uri("/v1/chat/completions").header(CacheEligibility.CACHEABLE_HEADER, "1")
                .bodyValue(payload).exchange().expectStatus().isOk().expectHeader()
                .valueEquals(SseReplayEngine.X_MIQROKEY_CACHE, "L1");
        assertThat(ProbeCacheConfig.L2_GET_COUNT.get()).isEqualTo(1);
        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    private static void awaitPutCount(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (ProbeCacheConfig.L2_PUT_COUNT.get() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
    }
}
