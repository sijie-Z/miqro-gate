package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import com.miqroera.miqrokey.testing.InMemoryRouteSnapshotProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gemini {@code generateContent} inbound, step 1 (ADR-0030 §6.1): the path is
 * recognized and routed into the shared proxy kernel, where the existing
 * protocol-declaration gate rejects it with {@code 400 PROTOCOL_MISMATCH}
 * because no product declares {@link com.miqroera.miqrokey.spi.ProtocolFamily#GEMINI_GENERATE_CONTENT}
 * yet. That is the intended intermediate state: no product-catalog, usage,
 * pricing, or routing work has landed.
 *
 * <p>
 * The envelope for a recognized Gemini path is Google-shaped
 * ({@code {"error":{"code":...,"message":...,"status":...}}}); unrecognized
 * {@code /v1beta/**} paths keep the pre-existing OpenAI-compatible shape.
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=false", "miqrokey.crypto.enabled=false", "miqrokey.cache.enabled=false",
        "spring.main.web-application-type=reactive"})
@AutoConfigureWebTestClient
@Import(GatewayAuthTestConfig.class)
@DisplayName("Gemini generateContent inbound (step 1)")
class GeminiInboundContractTest {

    private static final String GENERATE_PATH = "/v1beta/models/gemini-2.5-pro:generateContent";
    private static final String STREAM_PATH = "/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse";
    private static final String GEMINI_REQUEST_BODY = "{\"contents\":[{\"parts\":[{\"text\":\"hello\"}]}]}";

    private static final AnthropicMockProvider mockProvider = new AnthropicMockProvider();

    @DynamicPropertySource
    static void configureUpstream(DynamicPropertyRegistry registry) {
        registry.add("miqrokey.gateway.upstream.url", mockProvider::getBaseUrl);
    }

    @AfterAll
    static void stopMockProvider() {
        mockProvider.close();
    }

    @Autowired
    private WebTestClient webTestClient;
    @Autowired
    private InMemoryRouteSnapshotProvider snapshotProvider;
    @Autowired
    private Environment environment;

    @BeforeEach
    @AfterEach
    void resetSnapshotAndUpstream() {
        snapshotProvider.install(GatewayTestKeys.snapshot(upstreamUrl(), GatewayTestKeys.DEFAULT_KEY,
                GatewayTestKeys.OTHER_KEY, GatewayTestKeys.GRANT_LIMITED_KEY, GatewayTestKeys.UPSTREAM_LIMITED_KEY,
                GatewayTestKeys.NO_UPSTREAM_KEY, GatewayTestKeys.UNKNOWN_PRODUCT_KEY, GatewayTestKeys.MULTI_BOUND_KEY,
                GatewayTestKeys.MULTI_BOUND_KEY_SECOND));
        mockProvider.reset();
    }

    @Test
    @DisplayName("generateContent is recognized, reaches the protocol gate, and is rejected without contacting upstream")
    void generateContentIsRecognizedAndRejectedByProtocolGate() {
        installProductProtocols(Set.of("OPENAI_COMPATIBLE"));

        webTestClient.post().uri(GENERATE_PATH).bodyValue(GEMINI_REQUEST_BODY).exchange().expectStatus().isBadRequest()
                .expectHeader().exists(SseReplayEngine.X_MIQROKEY_REQUEST_ID)
                .expectBody().jsonPath("$.error.code").isEqualTo(400).jsonPath("$.error.status")
                .isEqualTo("INVALID_REQUEST").jsonPath("$.error.message")
                .value(message -> assertThat(message.toString()).contains("GEMINI_GENERATE_CONTENT")
                        .contains("declared: OPENAI_COMPATIBLE"))
                .jsonPath("$.error.type").doesNotExist();

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    @Test
    @DisplayName("streamGenerateContent with alt=sse is recognized the same way")
    void streamGenerateContentIsRecognizedAndRejectedByProtocolGate() {
        installProductProtocols(Set.of("OPENAI_COMPATIBLE"));

        webTestClient.post().uri(STREAM_PATH).bodyValue(GEMINI_REQUEST_BODY).exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error.code").isEqualTo(400).jsonPath("$.error.status")
                .isEqualTo("INVALID_REQUEST");

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    @Test
    @DisplayName("shapes that only look like Gemini are 404 unsupported_path in the existing envelope")
    void nonGeminiBetaShapesAreUnsupportedPaths() {
        List<String> rejected = List.of("/v1beta/models/foo:countTokens", "/v1beta/models/:generateContent",
                "/v1beta/models/a/b:generateContent", "/v1beta/openai/chat/completions");

        for (String path : rejected) {
            webTestClient.post().uri(path).bodyValue(GEMINI_REQUEST_BODY).exchange().expectStatus().isNotFound()
                    .expectHeader().exists(SseReplayEngine.X_MIQROKEY_REQUEST_ID)
                    .expectBody().jsonPath("$.error.type").isEqualTo("unsupported_path")
                    // Not one of the two recognized shapes: no Google envelope.
                    .jsonPath("$.error.code").doesNotExist();
        }

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    @Test
    @DisplayName("a non-POST method on a recognized Gemini path is 405 in the Google envelope")
    void nonPostOnGeminiPathIsMethodNotAllowed() {
        webTestClient.get().uri(GENERATE_PATH).exchange().expectStatus().isEqualTo(405)
                .expectHeader().exists(SseReplayEngine.X_MIQROKEY_REQUEST_ID)
                .expectBody().jsonPath("$.error.code").isEqualTo(405).jsonPath("$.error.status")
                .isEqualTo("METHOD_NOT_ALLOWED").jsonPath("$.error.type").doesNotExist();

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    @Test
    @DisplayName("a non-POST method on any other /v1beta path is 405 in the existing OpenAI envelope")
    void nonPostOnOtherBetaPathIsMethodNotAllowed() {
        webTestClient.get().uri("/v1beta/other").exchange().expectStatus().isEqualTo(405)
                .expectHeader().exists(SseReplayEngine.X_MIQROKEY_REQUEST_ID)
                .expectBody().jsonPath("$.error.type").isEqualTo("method_not_allowed");

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    private void installProductProtocols(Set<String> declared) {
        snapshotProvider.install(GatewayTestKeys.snapshotWithProductProtocols(upstreamUrl(),
                Map.of(GatewayTestKeys.PRODUCT_ID, declared), GatewayTestKeys.DEFAULT_KEY));
    }

    private String upstreamUrl() {
        String url = environment.getProperty("miqrokey.gateway.upstream.url");
        assertThat(url).isNotBlank();
        return url;
    }
}
