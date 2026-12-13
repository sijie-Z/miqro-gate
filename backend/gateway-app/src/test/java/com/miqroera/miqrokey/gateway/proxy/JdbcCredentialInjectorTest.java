package com.miqroera.miqrokey.gateway.proxy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.miqroera.miqrokey.domain.crypto.EncryptedSecret;
import com.miqroera.miqrokey.domain.crypto.KeyEncryptionProvider;
import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import com.miqroera.miqrokey.gateway.vkey.AuthContext;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import com.miqroera.miqrokey.testing.InMemoryRouteSnapshotProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit coverage for the auth-scheme interpretation in the production injector:
 * the optional {@code header} type introduced for Google
 * ({@code x-goog-api-key}), the unchanged bearer prefix, and the explicit
 * warning when an unknown type falls back to bearer.
 */
@DisplayName("JdbcCredentialInjector auth schemes")
class JdbcCredentialInjectorTest {

    private static final byte[] SECRET = "fixture-upstream-secret".getBytes(StandardCharsets.UTF_8);
    private static final String BASE_URL = "https://upstream.example";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final KeyEncryptionProvider crypto = new TestCrypto();

    @Test
    @DisplayName("header scheme sends the secret verbatim in the declared header")
    void headerSchemeSendsNamedHeader() {
        GatewayTestKeys.KeyFixture key = GatewayTestKeys.DEFAULT_KEY
                .withAuthScheme("{\"type\":\"header\",\"header\":\"x-goog-api-key\"}");
        CredentialInjector.InjectedCredential resolved = resolve(key);

        assertThat(resolved.headerName()).isEqualTo("x-goog-api-key");
        assertThat(resolved.headerValue()).isEqualTo("fixture-upstream-secret");
        assertThat(resolved.baseUrl()).isEqualTo(BASE_URL);
    }

    @Test
    @DisplayName("bearer scheme keeps the historical Bearer prefix")
    void bearerSchemeKeepsPrefix() {
        CredentialInjector.InjectedCredential resolved = resolve(GatewayTestKeys.DEFAULT_KEY);

        assertThat(resolved.headerName()).isEqualTo("authorization");
        assertThat(resolved.headerValue()).isEqualTo("Bearer fixture-upstream-secret");
    }

    @Test
    @DisplayName("unknown type still falls back to bearer and the WARN states the upstream consequence")
    void unknownTypeFallsBackAndWarns() {
        Logger logger = (Logger) LoggerFactory.getLogger(JdbcCredentialInjector.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            CredentialInjector.InjectedCredential resolved = resolve(
                    GatewayTestKeys.DEFAULT_KEY.withAuthScheme("{\"type\":\"oauth2\",\"header\":\"x-oauth\"}"));

            assertThat(resolved.headerName()).isEqualTo("x-oauth");
            assertThat(resolved.headerValue()).isEqualTo("Bearer fixture-upstream-secret");
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("Unknown auth_scheme type 'oauth2'")
                        .contains("falling back to bearer semantics").contains("Bearer prefix in header 'x-oauth'")
                        .contains("rejected by the provider");
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("unknown type without a header names the authorization default in the WARN")
    void unknownTypeWithoutHeaderWarnsDefaultHeader() {
        Logger logger = (Logger) LoggerFactory.getLogger(JdbcCredentialInjector.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            CredentialInjector.InjectedCredential resolved = resolve(
                    GatewayTestKeys.DEFAULT_KEY.withAuthScheme("{\"type\":\"oauth2\"}"));

            assertThat(resolved.headerName()).isEqualTo("authorization");
            assertThat(resolved.headerValue()).isEqualTo("Bearer fixture-upstream-secret");
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("Unknown auth_scheme type 'oauth2'")
                        .contains("Bearer prefix in header 'authorization'");
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("raw scheme keeps sending the secret verbatim in x-api-key")
    void rawSchemeKeepsVerbatimValue() {
        CredentialInjector.InjectedCredential resolved = resolve(
                GatewayTestKeys.DEFAULT_KEY.withAuthScheme("{\"type\":\"raw\"}"));

        assertThat(resolved.headerName()).isEqualTo("x-api-key");
        assertThat(resolved.headerValue()).isEqualTo("fixture-upstream-secret");
    }

    @Test
    @DisplayName("missing header name for type=header falls back to x-api-key with a WARN")
    void headerTypeWithoutHeaderNameFallsBack() {
        Logger logger = (Logger) LoggerFactory.getLogger(JdbcCredentialInjector.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            CredentialInjector.InjectedCredential resolved = resolve(
                    GatewayTestKeys.DEFAULT_KEY.withAuthScheme("{\"type\":\"header\"}"));

            assertThat(resolved.headerName()).isEqualTo("x-api-key");
            assertThat(resolved.headerValue()).isEqualTo("fixture-upstream-secret");
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("type 'header' has no header name")
                        .contains("falling back to x-api-key");
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    private CredentialInjector.InjectedCredential resolve(GatewayTestKeys.KeyFixture key) {
        RouteSnapshot snapshot = GatewayTestKeys.snapshot(BASE_URL, key);
        InMemoryRouteSnapshotProvider snapshots = new InMemoryRouteSnapshotProvider(snapshot);
        ObjectProvider<KeyEncryptionProvider> cryptoProvider = new StaticListableBeanFactory(Map.of("crypto", crypto))
                .getBeanProvider(KeyEncryptionProvider.class);
        JdbcCredentialInjector injector = new JdbcCredentialInjector(snapshots, cryptoProvider, Schedulers.immediate(),
                objectMapper);
        AuthContext ctx = new AuthContext(key.keyRecord(GatewayTestKeys.TENANT_ID), key.bindingRecord(),
                Set.copyOf(key.models()), snapshot);
        CredentialInjector.InjectedCredential credential = injector.resolve(ctx).block();
        assertThat(credential).isNotNull();
        return credential;
    }

    /** Returns a fresh plaintext array: the injector owns and wipes it. */
    private static final class TestCrypto implements KeyEncryptionProvider {
        @Override
        public EncryptedSecret encrypt(byte[] plaintext, UUID tenantId, UUID credentialId) {
            throw new UnsupportedOperationException("not needed by these tests");
        }

        @Override
        public byte[] decrypt(EncryptedSecret encrypted, UUID tenantId, UUID credentialId) {
            return SECRET.clone();
        }

        @Override
        public EncryptedSecret reEncrypt(EncryptedSecret encrypted, UUID tenantId, UUID credentialId) {
            throw new UnsupportedOperationException("not needed by these tests");
        }

        @Override
        public String activeKeyVersion() {
            return "v1";
        }
    }
}
