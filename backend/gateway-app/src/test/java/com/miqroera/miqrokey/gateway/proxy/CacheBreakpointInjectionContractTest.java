package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.gateway.GatewayAuthTestConfig;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end contract for ADR-0023: an opted-in key gets {@code cache_control}
 * breakpoints spliced into the forwarded {@code POST /v1/messages} body, while
 * every other key and path stays byte-identical.
 *
 * <p>
 * The OFF path is also covered by the untouched
 * {@code AnthropicProxyContractTest$PromptCachePassthrough} contract; this
 * class adds the positive path and the boundaries (other paths, malformed
 * bodies, metrics).
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=false", "miqrokey.crypto.enabled=false",
        "spring.main.web-application-type=reactive"})
@AutoConfigureWebTestClient
@Import(GatewayAuthTestConfig.class)
@DisplayName("ADR-0023 cache breakpoint injection contract")
class CacheBreakpointInjectionContractTest {

    private static final String MARKER = ",\"cache_control\":{\"type\":\"ephemeral\"}";

    private static final String MESSAGES_BODY = """
            {"model":"demo-model","max_tokens":16,"system":[{"type":"text","text":"sys"}],\
            "tools":[{"name":"t1","description":"d","input_schema":{"type":"object"}}],\
            "messages":[{"role":"user","content":[{"type":"text","text":"hello"}]}]}""";

    private static final AnthropicMockProvider mockProvider = new AnthropicMockProvider();

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ObjectMapper objectMapper;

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
    @DisplayName("a BREAKPOINTS key gets markers on /v1/messages; only added bytes differ")
    void optedInKeyInjectsOnMessages() {
        configureOkResponse();
        double injectedBefore = counter("injected");

        webTestClient.post().uri("/v1/messages")
                .header("Authorization", "Bearer " + GatewayTestKeys.CACHE_INJECTION_KEY.presented())
                .bodyValue(MESSAGES_BODY).exchange().expectStatus().isOk();

        var captured = mockProvider.getCapturedRequests();
        assertThat(captured).hasSize(1);
        byte[] forwarded = captured.get(0).bodyBytes;
        assertThat(forwarded).isNotEqualTo(bytes(MESSAGES_BODY));

        JsonNode root = objectMapper.readTree(forwarded);
        assertThat(root.get("tools").get(0).has("cache_control")).isTrue();
        assertThat(root.get("system").get(0).has("cache_control")).isTrue();
        assertThat(root.get("messages").get(0).get("content").get(0).has("cache_control")).isTrue();

        // B1 proof over the wire: removing the inserted substrings reproduces
        // the exact bytes the client sent — every other byte is untouched.
        assertThat(text(forwarded).replace(MARKER, "")).isEqualTo(MESSAGES_BODY);
        assertThat(counter("injected")).isEqualTo(injectedBefore + 1);
    }

    @Test
    @DisplayName("an OFF key stays byte-identical on /v1/messages")
    void offKeyIsByteIdentical() {
        configureOkResponse();
        double injectedBefore = counter("injected");
        double skippedBefore = counter("skipped");

        webTestClient.post().uri("/v1/messages").bodyValue(MESSAGES_BODY).exchange().expectStatus().isOk();

        var captured = mockProvider.getCapturedRequests();
        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).bodyBytes).isEqualTo(bytes(MESSAGES_BODY));
        // DISABLED is not a counted outcome: the series stay at their values.
        assertThat(counter("injected")).isEqualTo(injectedBefore);
        assertThat(counter("skipped")).isEqualTo(skippedBefore);
    }

    @Test
    @DisplayName("a BREAKPOINTS key is not injected on OpenAI chat/responses paths")
    void optedInKeyIsNotInjectedOnOpenAiPaths() {
        configureOkResponse();
        double injectedBefore = counter("injected");
        double skippedBefore = counter("skipped");

        String chat = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        webTestClient.post().uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + GatewayTestKeys.CACHE_INJECTION_KEY.presented()).bodyValue(chat)
                .exchange().expectStatus().isOk();

        String responses = "{\"model\":\"gpt-4o-mini\",\"input\":\"hi\"}";
        webTestClient.post().uri("/v1/responses")
                .header("Authorization", "Bearer " + GatewayTestKeys.CACHE_INJECTION_KEY.presented())
                .bodyValue(responses).exchange().expectStatus().isOk();

        var captured = mockProvider.getCapturedRequests();
        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).bodyBytes).isEqualTo(bytes(chat));
        assertThat(captured.get(1).bodyBytes).isEqualTo(bytes(responses));
        // NOT_APPLICABLE is not a counted outcome.
        assertThat(counter("injected")).isEqualTo(injectedBefore);
        assertThat(counter("skipped")).isEqualTo(skippedBefore);
    }

    @Test
    @DisplayName("a malformed body on a BREAKPOINTS key is forwarded untouched and counted skipped")
    void malformedBodyIsForwardedUntouched() {
        configureOkResponse();
        double skippedBefore = counter("skipped");
        String malformed = "{\"model\":\"demo-model\",\"tools\":[{\"name\":";

        webTestClient.post().uri("/v1/messages")
                .header("Authorization", "Bearer " + GatewayTestKeys.CACHE_INJECTION_KEY.presented())
                .bodyValue(malformed).exchange().expectStatus().isOk();

        var captured = mockProvider.getCapturedRequests();
        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).bodyBytes).isEqualTo(bytes(malformed));
        assertThat(counter("skipped")).isEqualTo(skippedBefore + 1);
    }

    // -------------------------------------------------------------------

    private void configureOkResponse() {
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body("{\"ok\":true}").build());
    }

    private double counter(String outcome) {
        var counter = meterRegistry.find("miqrokey_gateway_cache_injection_total").tag("outcome", outcome).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.UTF_8);
    }
}
