package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.domain.crypto.EncryptedSecret;
import com.miqroera.miqrokey.domain.crypto.KeyEncryptionProvider;
import com.miqroera.miqrokey.domain.crypto.VirtualKeyCrypto;
import com.miqroera.miqrokey.queue.UsageEventBus;
import com.miqroera.miqrokey.route.RouteSnapshotProvider;
import com.miqroera.miqrokey.testing.AnthropicMockProvider;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import com.miqroera.miqrokey.testing.InMemoryRouteSnapshotProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.webtestclient.autoconfigure.WebTestClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import reactor.core.scheduler.Scheduler;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gemini auth plumbing end-to-end (ADR-0030 §6 step 3, unblocked half): a
 * fixture product declaring {@code GEMINI_GENERATE_CONTENT} with
 * {@code {"type":"header","header":"x-goog-api-key"}} serves a recognized
 * {@code /v1beta/models/{model}:action} path through the <b>production</b>
 * {@link JdbcCredentialInjector}, so the upstream sees the named header, the
 * original path and query, and the usage fact carries the <b>path</b> model.
 *
 * <p>
 * The same fixture also proves the three pre-existing {@code /v1/**} shapes
 * still take their model from the body untouched. This test does not touch the
 * signed catalog: the product/protocol/auth-scheme values live only in the
 * in-memory route snapshot, which is what a signed catalog entry would produce
 * after the seed.
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "miqrokey.gateway.persistence.enabled=true", "miqrokey.gateway.route-snapshot.refresh-interval=1h",
        "miqrokey.crypto.enabled=false", "miqrokey.cache.enabled=false", "spring.flyway.enabled=true"})
@AutoConfigureWebTestClient
@Import(GeminiAuthIntegrationTest.GeminiTestConfig.class)
@Tag("integration")
@DisplayName("Gemini auth plumbing end-to-end (header scheme, path model)")
class GeminiAuthIntegrationTest {

    private static final String GENERATE_PATH = "/v1beta/models/gemini-2.5-pro:generateContent";
    private static final String STREAM_PATH = "/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse";
    private static final String GEMINI_REQUEST_BODY = "{\"contents\":[{\"parts\":[{\"text\":\"hello\"}]}]}";
    private static final String GEMINI_BODY_MODEL = "gemini-body-model-must-not-win";
    private static final String GEMINI_MODEL = "gemini-2.5-pro";
    private static final String GEMINI_UPSTREAM_SECRET = "test-gemini-upstream-key";
    private static final String HEADER_AUTH_SCHEME = "{\"type\":\"header\",\"header\":\"x-goog-api-key\"}";

    /** Declared for the fixture product: all four inbound families we exercise. */
    private static final Set<String> FIXTURE_MODELS = Set.of(GEMINI_MODEL, "gpt-4o-mini");

    private static final GatewayTestKeys.KeyFixture GEMINI_KEY = GatewayTestKeys.UNKNOWN_PRODUCT_KEY
            .withModels(FIXTURE_MODELS).withAuthScheme(HEADER_AUTH_SCHEME);

    private static final AnthropicMockProvider mockProvider = new AnthropicMockProvider();
    private static final Path ENC_KEY_FILE = KeyFiles.write("gemini-auth-enc.key");
    private static final Path HMAC_KEY_FILE = KeyFiles.write("gemini-auth-hmac.key");

    private static final PostgreSQLContainer<?> POSTGRES;

    static {
        POSTGRES = new PostgreSQLContainer<>(DockerImageName
                .parse("postgres:17.12-alpine@sha256:cc4e2396139bef278ab10859a6c70354cdf388d845381a01ca0aadce12f104c0")
                .asCompatibleSubstituteFor("postgres")).withDatabaseName("miqrokey_test").withUsername("miqrokey_test")
                .withPassword("miqrokey_test");
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("miqrokey.gateway.upstream.url", mockProvider::getBaseUrl);
        registry.add("miqrokey.gateway.upstream.allowed-cidrs", () -> "127.0.0.0/8, ::1/128");
        registry.add("miqrokey.gateway.persistence.url", POSTGRES::getJdbcUrl);
        registry.add("miqrokey.gateway.persistence.username", POSTGRES::getUsername);
        registry.add("miqrokey.gateway.persistence.password", POSTGRES::getPassword);
        registry.add("miqrokey.crypto.encryption.versions.v1", () -> ENC_KEY_FILE.toString());
        registry.add("miqrokey.crypto.hmac.versions.v1", () -> HMAC_KEY_FILE.toString());
    }

    @Autowired
    private WebTestClient webTestClient;
    @Autowired
    private NamedParameterJdbcTemplate jdbc;
    @Autowired
    private UsageEventBus usageEventBus;
    @Autowired
    private InMemoryRouteSnapshotProvider snapshots;
    @Autowired
    private Environment environment;

    @BeforeAll
    static void seedTenant() {
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();
        new NamedParameterJdbcTemplate(
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()))
                .update("""
                        INSERT INTO tenants (id, code, name, status, version, created_at, updated_at)
                        VALUES (:id, 'gemini-auth-test', 'Gemini Auth Test', 'ACTIVE', 0, now(), now())
                        """, new MapSqlParameterSource().addValue("id", GatewayTestKeys.TENANT_ID));
    }

    @AfterAll
    static void stopMockProvider() {
        mockProvider.close();
    }

    @BeforeEach
    void resetFixtures() {
        snapshots
                .install(GatewayTestKeys.snapshotWithProductProtocols(upstreamUrl(),
                        Map.of(GEMINI_KEY.productId(),
                                Set.of("GEMINI_GENERATE_CONTENT", "ANTHROPIC_MESSAGES", "OPENAI_COMPATIBLE")),
                        GEMINI_KEY));
        resetMock();
    }

    private void resetMock() {
        mockProvider.reset();
        mockProvider.configure(AnthropicMockProvider.ResponseConfig.builder().statusCode(200)
                .contentType("application/json").body("{\"ok\":true}").build());
    }

    @Test
    @DisplayName("Gemini request uses header auth, verbatim path, and the path model for usage")
    void geminiRequestUsesHeaderAuthAndPathModel() throws Exception {
        EntityExchangeResult<byte[]> result = webTestClient.post().uri(GENERATE_PATH).bodyValue(GEMINI_REQUEST_BODY)
                .exchange().expectStatus().isOk().expectBody().returnResult();

        assertThat(mockProvider.getCapturedRequests()).hasSize(1);
        AnthropicMockProvider.CapturedRequest captured = mockProvider.getCapturedRequests().get(0);
        assertThat(captured.method).isEqualTo("POST");
        assertThat(captured.path).isEqualTo(GENERATE_PATH);
        // The product's declared scheme replaced the client's Virtual Key header.
        assertThat(captured.header("x-goog-api-key")).isEqualTo(GEMINI_UPSTREAM_SECRET);
        assertThat(captured.header("authorization")).isNull();
        // Transparent body: the gateway did not inject a model field.
        assertThat(captured.body).isEqualTo(GEMINI_REQUEST_BODY);

        String requestId = requestId(result);
        assertThat(awaitUsageEvent(requestId)).containsEntry("model_id", GEMINI_MODEL);
        assertThat(awaitLifecycleRow(requestId)).containsEntry("model_id", GEMINI_MODEL).containsEntry("wire_protocol",
                "GEMINI_GENERATE_CONTENT");
    }

    @Test
    @DisplayName("streamGenerateContent keeps its query string and path model")
    void streamingPathQueryAndModelArePreserved() throws Exception {
        mockProvider.configure(
                AnthropicMockProvider.ResponseConfig.builder().statusCode(200).contentType("text/event-stream")
                        .body("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hi\"}]}}]}\n\n").build());

        EntityExchangeResult<byte[]> result = webTestClient.post().uri(STREAM_PATH).bodyValue(GEMINI_REQUEST_BODY)
                .exchange().expectStatus().isOk().expectBody().returnResult();

        assertThat(mockProvider.getCapturedRequests()).hasSize(1);
        assertThat(mockProvider.getCapturedRequests().get(0).path).isEqualTo(STREAM_PATH);
        assertThat(awaitLifecycleRow(requestId(result))).containsEntry("model_id", GEMINI_MODEL);
    }

    @Test
    @DisplayName("a path model outside the key's whitelist is rejected before any upstream call")
    void pathModelOutsideWhitelistIsRejected() {
        webTestClient.post().uri("/v1beta/models/gemini-not-allowed:generateContent").bodyValue(GEMINI_REQUEST_BODY)
                .exchange().expectStatus().isForbidden().expectBody().jsonPath("$.error.code").isEqualTo(403)
                .jsonPath("$.error.status").isEqualTo("PERMISSION_DENIED").jsonPath("$.error.message")
                .value(message -> assertThat(message.toString()).contains("gemini-not-allowed"));

        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    @Test
    @DisplayName("a Gemini body field named model does not override the path model")
    void bodyModelIsIgnoredForGeminiPaths() throws Exception {
        String body = "{\"model\":\"" + GEMINI_BODY_MODEL + "\",\"contents\":[]}";

        EntityExchangeResult<byte[]> result = webTestClient.post().uri(GENERATE_PATH).bodyValue(body).exchange()
                .expectStatus().isOk().expectBody().returnResult();

        assertThat(awaitUsageEvent(requestId(result))).containsEntry("model_id", GEMINI_MODEL);
    }

    @Test
    @DisplayName("the three /v1/** shapes still take their model from the body")
    void existingPathsStillUseBodyModel() throws Exception {
        Map<String, String> bodies = Map.of("/v1/chat/completions",
                "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", "/v1/messages",
                "{\"model\":\"gpt-4o-mini\",\"max_tokens\":16,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "/v1/responses", "{\"model\":\"gpt-4o-mini\",\"input\":\"hi\"}");

        for (Map.Entry<String, String> request : bodies.entrySet()) {
            resetMock();
            EntityExchangeResult<byte[]> result = webTestClient.post().uri(request.getKey())
                    .bodyValue(request.getValue()).exchange().expectStatus().isOk().expectBody().returnResult();

            assertThat(mockProvider.getCapturedRequests()).as("upstream calls for %s", request.getKey()).hasSize(1);
            assertThat(mockProvider.getCapturedRequests().get(0).path).isEqualTo(request.getKey());
            assertThat(awaitUsageEvent(requestId(result))).as("usage model for %s", request.getKey())
                    .containsEntry("model_id", "gpt-4o-mini");
        }

        // Body model still drives the whitelist on the non-Gemini shapes.
        mockProvider.reset();
        webTestClient.post().uri("/v1/chat/completions").bodyValue("{\"model\":\"denied-model\",\"messages\":[]}")
                .exchange().expectStatus().isForbidden().expectBody().jsonPath("$.error.type")
                .isEqualTo("model_not_allowed");
        assertThat(mockProvider.getCapturedRequests()).isEmpty();
    }

    private String requestId(EntityExchangeResult<byte[]> result) {
        String requestId = result.getResponseHeaders().getFirst(SseReplayEngine.X_MIQROKEY_REQUEST_ID);
        assertThat(requestId).isNotBlank();
        return requestId;
    }

    private Map<String, Object> awaitUsageEvent(String gatewayRequestId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            usageEventBus.flush();
            var rows = jdbc.queryForList("""
                    SELECT * FROM usage_event
                    WHERE tenant_id = :tenantId AND gateway_request_id = :gid
                    ORDER BY occurred_at DESC LIMIT 1
                    """, new MapSqlParameterSource().addValue("tenantId", GatewayTestKeys.TENANT_ID).addValue("gid",
                    gatewayRequestId));
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("No usage_event row for request " + gatewayRequestId + " within 15s");
    }

    private Map<String, Object> awaitLifecycleRow(String gatewayRequestId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            usageEventBus.flush();
            var rows = jdbc.queryForList("""
                    SELECT * FROM request_usage_records
                    WHERE tenant_id = :tenantId AND gateway_request_id = :gid
                    ORDER BY started_at DESC LIMIT 1
                    """, new MapSqlParameterSource().addValue("tenantId", GatewayTestKeys.TENANT_ID).addValue("gid",
                    gatewayRequestId));
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
            Thread.sleep(100);
        }
        throw new AssertionError("No request_usage_records row for request " + gatewayRequestId + " within 15s");
    }

    private String upstreamUrl() {
        String url = environment.getProperty("miqrokey.gateway.upstream.url");
        assertThat(url).isNotBlank();
        return url;
    }

    /**
     * Test wiring: fixture keys, an in-memory route snapshot carrying the Gemini
     * product declaration, and the production injector over a deterministic
     * decryptor — so the e2e exercises {@code parseAuthScheme} for real.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class GeminiTestConfig {

        @Bean
        @Primary
        VirtualKeyCrypto geminiTestVirtualKeyCrypto() {
            return GatewayTestKeys.crypto();
        }

        @Bean
        @Primary
        InMemoryRouteSnapshotProvider geminiRouteSnapshots(Environment environment) {
            String baseUrl = environment.getProperty("miqrokey.gateway.upstream.url");
            return new InMemoryRouteSnapshotProvider(
                    GatewayTestKeys.snapshotWithProductProtocols(baseUrl,
                            Map.of(GEMINI_KEY.productId(),
                                    Set.of("GEMINI_GENERATE_CONTENT", "ANTHROPIC_MESSAGES", "OPENAI_COMPATIBLE")),
                            GEMINI_KEY));
        }

        @Bean
        KeyEncryptionProvider geminiTestKeyEncryptionProvider() {
            return new KeyEncryptionProvider() {
                @Override
                public EncryptedSecret encrypt(byte[] plaintext, UUID tenantId, UUID credentialId) {
                    return new EncryptedSecret(plaintext.clone(), new byte[]{1}, "v1");
                }

                @Override
                public byte[] decrypt(EncryptedSecret secret, UUID tenantId, UUID credentialId) {
                    return GEMINI_UPSTREAM_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }

                @Override
                public EncryptedSecret reEncrypt(EncryptedSecret secret, UUID tenantId, UUID credentialId) {
                    return secret;
                }

                @Override
                public String activeKeyVersion() {
                    return "v1";
                }
            };
        }

        @Bean
        @Primary
        CredentialInjector geminiCredentialInjector(RouteSnapshotProvider routeSnapshotProvider,
                ObjectProvider<KeyEncryptionProvider> keyEncryptionProvider, Scheduler credentialDecryptScheduler,
                ObjectMapper objectMapper) {
            return new JdbcCredentialInjector(routeSnapshotProvider, keyEncryptionProvider, credentialDecryptScheduler,
                    objectMapper);
        }

        @Bean
        WebTestClientBuilderCustomizer geminiClientCustomizer() {
            return builder -> builder.defaultHeader("Authorization", "Bearer " + GEMINI_KEY.presented());
        }
    }

    /** Writes a fresh random 32-byte key file (base64) for the crypto config. */
    private static final class KeyFiles {
        private static final SecureRandom RANDOM = new SecureRandom();

        static Path write(String name) {
            try {
                byte[] key = new byte[32];
                RANDOM.nextBytes(key);
                Path file = Files.createTempFile(name, ".key");
                Files.writeString(file, java.util.Base64.getEncoder().encodeToString(key));
                try {
                    Files.setPosixFilePermissions(file,
                            java.nio.file.attribute.PosixFilePermissions.fromString("r--------"));
                } catch (UnsupportedOperationException ignored) {
                    // Non-POSIX filesystem: permission check is skipped anyway.
                }
                return file;
            } catch (IOException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }
}
