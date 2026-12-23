package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.cache.GatewayResponseCache;
import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end gateway contracts for ADR-0031 Phase 1B:
 * <ul>
 * <li>D1: {@code POLICY_EXACT_WITH_TOOLS} caches deterministic headerless
 * requests with {@code tools}, separates multi-turn histories with the same
 * last user turn, honors {@code X-MiQroKey-Cacheable: 0} opt-out, skips
 * non-deterministic sampling, and never caches responses with
 * {@code tool_calls}.</li>
 * <li>D2: {@code RequestCoalescer} shares identical in-flight work even for a
 * {@code DISABLED} cache policy key without polluting L1/L2 or emitting
 * {@code X-MiQroKey-Cache: miss}.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=false", "miqrokey.crypto.enabled=false", "miqrokey.cache.enabled=true",
        "miqrokey.gateway.coalescer.enabled=true", "miqrokey.gateway.coalescer.wait-timeout=5s",
        "spring.main.web-application-type=reactive"})
@AutoConfigureWebTestClient
@Import(GatewayAuthTestConfig.class)
@DisplayName("ADR-0031 Phase 1B agent cache & decoupled coalescer contract")
class AgentCacheAndCoalescerContractTest {

    private static final String TEXT_ANSWER = "{\"id\":\"chatcmpl-text\",\"object\":\"chat.completion\","
            + "\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
            + "\"content\":\"summary-ok\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}}";

    private static final String TOOL_CALL_ANSWER = "{\"id\":\"chatcmpl-tool\",\"object\":\"chat.completion\","
            + "\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
            + "\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":"
            + "{\"name\":\"read_file\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}],"
            + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":5,\"total_tokens\":17}}";

    private static final AnthropicMockProvider mockProvider = new AnthropicMockProvider();

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private GatewayResponseCache responseCache;

    @DynamicPropertySource
    static void configureUpstream(DynamicPropertyRegistry registry) {
        registry.add("miqrokey.gateway.upstream.url", mockProvider::getBaseUrl);
    }

    @AfterAll
    static void stopMockProvider() {
        mockProvider.close();
    }

    @BeforeEach
    void resetCache() {
        responseCache.invalidateProject(GatewayTestKeys.TENANT_ID, GatewayTestKeys.PROJECT_ID);
    }

    @AfterEach
    void resetMockProvider() {
        mockProvider.reset();
        responseCache.invalidateProject(GatewayTestKeys.TENANT_ID, GatewayTestKeys.PROJECT_ID);
    }

    @Test
    @DisplayName("D1: POLICY_EXACT_WITH_TOOLS caches headerless tool requests and separates multi-turn histories")
    void agentKeyCachesWithoutHeaderAndSeparatesMultiTurnTools() throws Exception {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body(TEXT_ANSWER).build());

        String turnA = "{\"model\":\"gpt-4o-mini\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"ls\"}}],"
                + "\"messages\":[{\"role\":\"system\",\"content\":\"agent\"},{\"role\":\"user\",\"content\":\"step A\"},"
                + "{\"role\":\"assistant\",\"content\":\"done A\"},{\"role\":\"user\",\"content\":\"继续\"}]}";
        String turnB = "{\"model\":\"gpt-4o-mini\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"ls\"}}],"
                + "\"messages\":[{\"role\":\"system\",\"content\":\"agent\"},{\"role\":\"user\",\"content\":\"step B\"},"
                + "{\"role\":\"assistant\",\"content\":\"done B\"},{\"role\":\"user\",\"content\":\"继续\"}]}";

        // 1st request (no X-MiQroKey-Cacheable header): miss -> stored
        EntityExchangeResult<byte[]> first = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), turnA, null);
        assertThat(first.getStatus().value()).isEqualTo(200);
        assertThat(cacheHeader(first)).isEqualTo("miss");
        awaitL1AtLeast(1);

        // Repeat exact Turn A (no header): L1 hit without contacting upstream
        EntityExchangeResult<byte[]> hit = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), turnA, null);
        assertThat(hit.getStatus().value()).isEqualTo(200);
        assertThat(cacheHeader(hit)).isEqualTo("L1");
        assertThat(new String(hit.getResponseBody(), StandardCharsets.UTF_8)).isEqualTo(TEXT_ANSWER);
        assertThat(mockProvider.getCapturedRequests()).hasSize(1);

        // Turn B shares exact same system + last user "继续" + tools, differs ONLY in
        // prior turns:
        // full canonical key MUST miss rather than replay Turn A's answer.
        EntityExchangeResult<byte[]> otherHistory = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), turnB, null);
        assertThat(otherHistory.getStatus().value()).isEqualTo(200);
        assertThat(cacheHeader(otherHistory)).isEqualTo("miss");
        assertThat(mockProvider.getCapturedRequests()).hasSize(2);
        awaitL1AtLeast(2);
    }

    @Test
    @DisplayName("D1: X-MiQroKey-Cacheable: 0 opts out and temperature > 0 without seed skips cache")
    void agentKeyHonorsOptOutAndNonDeterministicTemp() {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body(TEXT_ANSWER).build());

        String det = "{\"model\":\"gpt-4o-mini\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"t\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"optout probe\"}]}";
        EntityExchangeResult<byte[]> optedOut = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), det, "0");
        assertThat(optedOut.getStatus().value()).isEqualTo(200);
        assertThat(cacheHeader(optedOut)).isNull();

        String warm = "{\"model\":\"gpt-4o-mini\",\"temperature\":0.7,\"tools\":[],\"messages\":[{\"role\":\"user\","
                + "\"content\":\"warm probe\"}]}";
        EntityExchangeResult<byte[]> warmResp1 = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), warm, null);
        EntityExchangeResult<byte[]> warmResp2 = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), warm, null);
        assertThat(cacheHeader(warmResp1)).isNull();
        assertThat(cacheHeader(warmResp2)).isNull();
        assertThat(mockProvider.getCapturedRequests()).hasSize(3);
    }

    @Test
    @DisplayName("D1: tool_calls in response prevent cache fill even on POLICY_EXACT_WITH_TOOLS")
    void agentKeyNeverCachesToolCallResponse() {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body(TOOL_CALL_ANSWER).build());

        String req = "{\"model\":\"gpt-4o-mini\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"read_file\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"read readme\"}]}";

        EntityExchangeResult<byte[]> r1 = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), req, null);
        EntityExchangeResult<byte[]> r2 = post(GatewayTestKeys.AGENT_CACHE_KEY.presented(), req, null);
        assertThat(cacheHeader(r1)).isEqualTo("miss");
        assertThat(cacheHeader(r2)).isEqualTo("miss");
        assertThat(mockProvider.getCapturedRequests()).hasSize(2);
    }

    @Test
    @DisplayName("D2: decoupled coalescer shares in-flight responses for DISABLED cache keys without persisting L1/L2")
    void decoupledCoalescerSharesInFlightWithoutCaching() throws Exception {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").responseDelay(Duration.ofMillis(700)).body(TEXT_ANSWER).build());

        String req = "{\"model\":\"gpt-4o-mini\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"search\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"coalesce without cache\"}]}";

        ExecutorService pool = Executors.newFixedThreadPool(2);
        EntityExchangeResult<byte[]> leaderResult;
        EntityExchangeResult<byte[]> waiterResult;
        try {
            Future<EntityExchangeResult<byte[]>> leader = pool
                    .submit(() -> post(GatewayTestKeys.CACHE_DISABLED_KEY.presented(), req, null));
            awaitUpstreamRequests(1);
            Future<EntityExchangeResult<byte[]>> waiter = pool
                    .submit(() -> post(GatewayTestKeys.CACHE_DISABLED_KEY.presented(), req, null));
            leaderResult = leader.get(30, TimeUnit.SECONDS);
            waiterResult = waiter.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(leaderResult.getStatus().value()).isEqualTo(200);
        // Decoupled non-cacheable leader must NOT misreport X-MiQroKey-Cache: miss.
        assertThat(cacheHeader(leaderResult)).isNull();
        assertThat(waiterResult.getStatus().value()).isEqualTo(200);
        assertThat(cacheHeader(waiterResult)).isEqualTo("coalesced");
        assertThat(new String(waiterResult.getResponseBody(), StandardCharsets.UTF_8)).isEqualTo(TEXT_ANSWER);
        assertThat(mockProvider.getCapturedRequests()).hasSize(1);

        // No persistent L1/L2 pollution: a subsequent sequential call hits upstream
        // again.
        assertThat(responseCache.l1Size()).isZero();
        EntityExchangeResult<byte[]> after = post(GatewayTestKeys.CACHE_DISABLED_KEY.presented(), req, null);
        assertThat(after.getStatus().value()).isEqualTo(200);
        assertThat(cacheHeader(after)).isNull();
        assertThat(mockProvider.getCapturedRequests()).hasSize(2);
    }

    private EntityExchangeResult<byte[]> post(String key, String body, String cacheableHeader) {
        WebTestClient.RequestBodySpec spec = webTestClient.post().uri("/v1/chat/completions").header("Authorization",
                "Bearer " + key);
        if (cacheableHeader != null) {
            spec = spec.header(CacheEligibility.CACHEABLE_HEADER, cacheableHeader);
        }
        return spec.bodyValue(body).exchange().expectBody().returnResult();
    }

    private static String cacheHeader(EntityExchangeResult<byte[]> res) {
        return res.getResponseHeaders() == null
                ? null
                : res.getResponseHeaders().getFirst(SseReplayEngine.X_MIQROKEY_CACHE);
    }

    private static void awaitUpstreamRequests(int minCount) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (mockProvider.getCapturedRequests().size() < minCount && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(mockProvider.getCapturedRequests()).hasSizeGreaterThanOrEqualTo(minCount);
    }

    private void awaitL1AtLeast(long minSize) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (responseCache.l1Size() < minSize && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(responseCache.l1Size()).isGreaterThanOrEqualTo(minSize);
    }
}
