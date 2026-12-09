package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import com.miqroera.miqrokey.testing.InMemoryRouteSnapshotProvider;
import org.junit.jupiter.api.AfterAll;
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

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the exact gateway-authored rejection bytes for the inbound paths that
 * existed before Gemini support ({@code /v1/messages}, {@code /v1/responses},
 * {@code /v1/chat/completions} and the shared {@code /v1/**} fallback).
 *
 * <p>
 * The Gemini work reuses the same controllers and the same error-envelope
 * helper, and its whole risk is that those bytes drift. Asserting the full
 * body (not a substring) makes any drift a test failure rather than a silent
 * contract change.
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
@DisplayName("Pre-Gemini /v1 rejection envelope byte regression")
class ProxyEnvelopeRegressionTest {

    private static final String METHOD_NOT_ALLOWED_ANTHROPIC = "{\"type\":\"error\",\"error\":{\"type\":\"method_not_allowed\","
            + "\"message\":\"Only POST is supported on this path\"}}";

    private static final String METHOD_NOT_ALLOWED_OPENAI = "{\"error\":{\"type\":\"method_not_allowed\","
            + "\"message\":\"Only POST is supported on this path\"}}";

    private static final String UNSUPPORTED_PATH_OPENAI = "{\"error\":{\"type\":\"unsupported_path\","
            + "\"message\":\"Only /v1/messages, /v1/responses, and /v1/chat/completions are supported\"}}";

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
    void resetSnapshotAndUpstream() {
        snapshotProvider.install(GatewayTestKeys.snapshot(upstreamUrl(), GatewayTestKeys.DEFAULT_KEY,
                GatewayTestKeys.OTHER_KEY, GatewayTestKeys.GRANT_LIMITED_KEY, GatewayTestKeys.UPSTREAM_LIMITED_KEY,
                GatewayTestKeys.NO_UPSTREAM_KEY, GatewayTestKeys.UNKNOWN_PRODUCT_KEY, GatewayTestKeys.MULTI_BOUND_KEY,
                GatewayTestKeys.MULTI_BOUND_KEY_SECOND));
        mockProvider.reset();
    }

    @Test
    @DisplayName("GET on /v1/messages keeps the exact Anthropic-shaped 405 envelope")
    void getOnMessagesKeepsAnthropicEnvelope() {
        expectExactEnvelope(webTestClient.get().uri("/v1/messages").exchange().expectStatus().isEqualTo(405),
                METHOD_NOT_ALLOWED_ANTHROPIC);
    }

    @Test
    @DisplayName("GET on /v1/responses keeps the exact OpenAI-shaped 405 envelope")
    void getOnResponsesKeepsOpenAiEnvelope() {
        expectExactEnvelope(webTestClient.get().uri("/v1/responses").exchange().expectStatus().isEqualTo(405),
                METHOD_NOT_ALLOWED_OPENAI);
    }

    @Test
    @DisplayName("GET on /v1/chat/completions keeps the exact OpenAI-shaped 405 envelope")
    void getOnChatCompletionsKeepsOpenAiEnvelope() {
        expectExactEnvelope(webTestClient.get().uri("/v1/chat/completions").exchange().expectStatus().isEqualTo(405),
                METHOD_NOT_ALLOWED_OPENAI);
    }

    @Test
    @DisplayName("an unknown /v1 path keeps the exact OpenAI-shaped 404 envelope")
    void unknownV1PathKeepsOpenAiEnvelope() {
        expectExactEnvelope(webTestClient.post().uri("/v1/unknown-path").bodyValue("{\"test\":true}").exchange()
                .expectStatus().isNotFound(), UNSUPPORTED_PATH_OPENAI);
    }

    private static void expectExactEnvelope(WebTestClient.ResponseSpec spec, String expectedBody) {
        byte[] body = spec.expectBody().returnResult().getResponseBody();
        assertThat(body).isNotNull();
        assertThat(new String(body, StandardCharsets.UTF_8)).isEqualTo(expectedBody);
        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    private String upstreamUrl() {
        String url = environment.getProperty("miqrokey.gateway.upstream.url");
        assertThat(url).isNotBlank();
        return url;
    }
}
