package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicFixtures;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.ChatFixtures;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import com.miqroera.miqrokey.testing.InMemoryRouteSnapshotProvider;
import com.miqroera.miqrokey.testing.ResponsesFixtures;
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

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Protocol mismatch guard: an inbound protocol family the bound product does
 * not declare is rejected with {@code 400 PROTOCOL_MISMATCH} after
 * authentication and before the request body is read, so the mock upstream sees
 * nothing. An empty declaration is "unknown" and must keep working (the column
 * defaults to {@code '[]'}); OpenAI Responses inbound must be satisfied by an
 * {@code OPENAI_COMPATIBLE} declaration, since no catalog product declares
 * {@code OPENAI_RESPONSES}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=false", "miqrokey.crypto.enabled=false", "miqrokey.cache.enabled=false",
        "spring.main.web-application-type=reactive"})
@AutoConfigureWebTestClient
@Import(GatewayAuthTestConfig.class)
@DisplayName("Inbound protocol vs product capability guard")
class ProtocolMismatchGuardTest {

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
        // Restore the shared context's default fixtures so this class can never
        // leak a restrictive protocol declaration into another suite.
        snapshotProvider.install(GatewayTestKeys.snapshot(upstreamUrl(), GatewayTestKeys.DEFAULT_KEY,
                GatewayTestKeys.OTHER_KEY, GatewayTestKeys.GRANT_LIMITED_KEY, GatewayTestKeys.UPSTREAM_LIMITED_KEY,
                GatewayTestKeys.NO_UPSTREAM_KEY, GatewayTestKeys.UNKNOWN_PRODUCT_KEY, GatewayTestKeys.MULTI_BOUND_KEY,
                GatewayTestKeys.MULTI_BOUND_KEY_SECOND));
        mockProvider.reset();
    }

    @Test
    @DisplayName("an Anthropic request to an OpenAI-only product is rejected before the upstream sees it")
    void anthropicRequestToOpenAiOnlyProductIsRejected() {
        installProductProtocols(Set.of("OPENAI_COMPATIBLE"));

        webTestClient.post().uri("/v1/messages")
                .header("Authorization", "Bearer " + GatewayTestKeys.DEFAULT_KEY.presented())
                .bodyValue(AnthropicFixtures.REQUEST_NON_STREAMING).exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.type").isEqualTo("error").jsonPath("$.error.type")
                .isEqualTo("PROTOCOL_MISMATCH").jsonPath("$.error.message")
                .value(message -> assertThat(message.toString()).contains("deepseek-payg-api")
                        .contains("ANTHROPIC_MESSAGES").contains("declared: OPENAI_COMPATIBLE"));

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    @Test
    @DisplayName("a product declaring ANTHROPIC_MESSAGES forwards Anthropic requests unchanged")
    void anthropicDeclarationForwardsAnthropicRequests() {
        configureSuccess(AnthropicFixtures.RESPONSE_BASIC);
        installProductProtocols(Set.of("ANTHROPIC_MESSAGES", "OPENAI_COMPATIBLE"));

        postMessagesWithFixtureKey().expectStatus().isOk();

        assertThat(mockProvider.getCapturedRequests()).hasSize(1);
    }

    @Test
    @DisplayName("an OPENAI_COMPATIBLE product forwards chat completions")
    void openAiCompatibleDeclarationForwardsChatCompletions() {
        configureSuccess(ChatFixtures.RESPONSE_BASIC);
        installProductProtocols(Set.of("OPENAI_COMPATIBLE"));

        webTestClient.post().uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + GatewayTestKeys.DEFAULT_KEY.presented())
                .bodyValue(ChatFixtures.REQUEST_NON_STREAMING).exchange().expectStatus().isOk();

        assertThat(mockProvider.getCapturedRequests()).hasSize(1);
    }

    @Test
    @DisplayName("Responses inbound is served by an OPENAI_COMPATIBLE declaration (OPENAI_RESPONSES is not required)")
    void responsesInboundIsServedByOpenAiCompatibleDeclaration() {
        configureSuccess(ResponsesFixtures.RESPONSE_BASIC);
        installProductProtocols(Set.of("OPENAI_COMPATIBLE"));

        webTestClient.post().uri("/v1/responses")
                .header("Authorization", "Bearer " + GatewayTestKeys.DEFAULT_KEY.presented())
                .bodyValue(ResponsesFixtures.REQUEST_NON_STREAMING).exchange().expectStatus().isOk();

        assertThat(mockProvider.getCapturedRequests()).hasSize(1);
    }

    @Test
    @DisplayName("an empty declaration is unknown, not unsupported: the request is forwarded")
    void emptyDeclarationForwardsEveryProtocol() {
        configureSuccess(AnthropicFixtures.RESPONSE_BASIC);
        installProductProtocols(Set.of());

        postMessagesWithFixtureKey().expectStatus().isOk();

        assertThat(mockProvider.getCapturedRequests()).hasSize(1);
    }

    private WebTestClient.ResponseSpec postMessagesWithFixtureKey() {
        return webTestClient.post().uri("/v1/messages")
                .header("Authorization", "Bearer " + GatewayTestKeys.DEFAULT_KEY.presented())
                .bodyValue(AnthropicFixtures.REQUEST_NON_STREAMING).exchange();
    }

    private void installProductProtocols(Set<String> declared) {
        snapshotProvider.install(GatewayTestKeys.snapshotWithProductProtocols(upstreamUrl(),
                Map.of(GatewayTestKeys.PRODUCT_ID, declared), GatewayTestKeys.DEFAULT_KEY));
    }

    private static void configureSuccess(String responseBody) {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body(responseBody).build());
    }

    private String upstreamUrl() {
        String url = environment.getProperty("miqrokey.gateway.upstream.url");
        assertThat(url).isNotBlank();
        return url;
    }
}
