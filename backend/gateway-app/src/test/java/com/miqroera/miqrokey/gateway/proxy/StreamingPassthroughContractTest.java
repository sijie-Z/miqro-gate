package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end gateway contract for ADR-0031 D5 Path B (zero-copy streaming
 * large-body passthrough when opt-in flag is enabled):
 * <ul>
 * <li>Forwards a body exceeding {@code max-proxy-buffer} (up to
 * {@code max-bytes}) byte-identically when top-level {@code model} is
 * authorized.</li>
 * <li>Fails closed with 400 {@code model_required} if top-level {@code model}
 * is absent from the prefix window.</li>
 * <li>Rejects disallowed models with 403 {@code model_not_allowed} before
 * contacting upstream.</li>
 * <li>Rejects bodies exceeding {@code max-bytes} with 413
 * {@code payload_too_large}.</li>
 * <li>Bypasses response cache even when {@code X-MiQroKey-Cacheable: 1} is
 * sent.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=false", "miqrokey.crypto.enabled=false", "miqrokey.cache.enabled=true",
        "miqrokey.gateway.upstream.max-proxy-buffer=16KB", "miqrokey.gateway.streaming-passthrough.enabled=true",
        "miqrokey.gateway.streaming-passthrough.max-bytes=128KB",
        "miqrokey.gateway.streaming-passthrough.prefix-bytes=4KB", "spring.main.web-application-type=reactive"})
@AutoConfigureWebTestClient
@Import(GatewayAuthTestConfig.class)
@DisplayName("ADR-0031 D5 streaming large-body passthrough contract")
class StreamingPassthroughContractTest {

    private static final String OK_ANSWER = "{\"id\":\"chatcmpl-stream-ok\",\"object\":\"chat.completion\","
            + "\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
            + "\"content\":\"large-ok\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":5000,\"completion_tokens\":10,\"total_tokens\":5010}}";

    private static final AnthropicMockProvider mockProvider = new AnthropicMockProvider();

    @Autowired
    private WebTestClient webTestClient;

    @DynamicPropertySource
    static void configureUpstream(DynamicPropertyRegistry registry) {
        registry.add("miqrokey.gateway.upstream.url", mockProvider::getBaseUrl);
    }

    @AfterAll
    static void stopMockProvider() {
        mockProvider.close();
    }

    @AfterEach
    void resetMockProvider() {
        mockProvider.reset();
    }

    @Test
    void streamsLargeAuthorizedBodyVerbatimAndBypassesCache() {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body(OK_ANSWER).build());

        String largeContent = "x".repeat(40_000);
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"" + largeContent
                + "\"}]}";
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);

        for (int i = 0; i < 2; i++) {
            webTestClient.post().uri("/v1/chat/completions")
                    .header("Authorization", "Bearer " + GatewayTestKeys.AGENT_CACHE_KEY.presented())
                    .header(CacheEligibility.CACHEABLE_HEADER, "1").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(payload).exchange().expectStatus().isOk().expectHeader()
                    .doesNotExist(SseReplayEngine.X_MIQROKEY_CACHE).expectBody(String.class)
                    .value(resp -> assertThat(resp).contains("large-ok"));
        }

        assertThat(mockProvider.getCapturedRequests()).hasSize(2);
        assertThat(mockProvider.getCapturedRequests().get(1).body).isEqualTo(body);
    }

    @Test
    void failsClosedWhenModelMissingFromPrefixWindow() {
        String largeContent = "y".repeat(40_000);
        String body = "{\"messages\":[{\"role\":\"user\",\"content\":\"" + largeContent
                + "\"}],\"model\":\"gpt-4o-mini\"}";

        webTestClient.post().uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + GatewayTestKeys.AGENT_CACHE_KEY.presented())
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isBadRequest()
                .expectBody(String.class).value(resp -> assertThat(resp).contains("model_required"));

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    @Test
    void rejectsDisallowedModelAndOversizedBodyBeforeUpstream() {
        String disallowed = "{\"model\":\"forbidden-model\",\"messages\":[{\"role\":\"user\",\"content\":\""
                + "z".repeat(40_000) + "\"}]}";
        webTestClient.post().uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + GatewayTestKeys.AGENT_CACHE_KEY.presented())
                .contentType(MediaType.APPLICATION_JSON).bodyValue(disallowed).exchange().expectStatus().isForbidden()
                .expectBody(String.class).value(resp -> assertThat(resp).contains("model_not_allowed"));

        String oversized = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\""
                + "o".repeat(160_000) + "\"}]}";
        webTestClient.post().uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + GatewayTestKeys.AGENT_CACHE_KEY.presented())
                .contentType(MediaType.APPLICATION_JSON).bodyValue(oversized).exchange().expectStatus().isEqualTo(413)
                .expectBody(String.class).value(resp -> assertThat(resp).contains("payload_too_large"));

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }
}
