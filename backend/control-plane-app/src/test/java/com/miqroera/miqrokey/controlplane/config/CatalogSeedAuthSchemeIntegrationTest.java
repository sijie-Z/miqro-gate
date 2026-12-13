package com.miqroera.miqrokey.controlplane.config;

import com.miqroera.miqrokey.adapters.catalog.ProviderCatalog;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The optional catalog {@code authScheme} reaches {@code provider_products},
 * and the existing {@code ON CONFLICT} clause does <b>not</b> rewrite it: a
 * startup seed must never silently change how stored credentials are presented
 * upstream.
 *
 * <p>
 * Uses a throwaway Ed25519-signed manifest so no built-in catalog resource (or
 * its release key) is touched. Fixture rows are removed afterwards.
 * </p>
 */
@SpringBootTest
@Tag("integration")
@DisplayName("Catalog seed: authScheme is inserted, never overwritten on conflict")
class CatalogSeedAuthSchemeIntegrationTest {

    private static final String HEADER_CODE = "auth-scheme-header-payg";
    private static final String DEFAULT_CODE = "auth-scheme-default-payg";
    private static final String VENDOR = "auth-scheme-fixture";

    static {
        AbstractControlPlaneIntegrationTest.POSTGRES.getJdbcUrl();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
    }

    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    CatalogSeedService seedService;

    @AfterEach
    void removeFixtureRows() {
        jdbc.update("DELETE FROM provider_products WHERE product_code IN (:a, :b)",
                new MapSqlParameterSource().addValue("a", HEADER_CODE).addValue("b", DEFAULT_CODE));
        jdbc.update("""
                DELETE FROM providers p
                WHERE p.slug = :slug
                  AND NOT EXISTS (SELECT 1 FROM provider_products pp WHERE pp.provider_id = p.id)
                """, new MapSqlParameterSource("slug", VENDOR));
    }

    @Test
    @DisplayName("declared header authScheme is seeded; an existing row keeps its value on conflict")
    void seededSchemeIsInsertOnly() {
        seedService.seedCatalog(fixtureCatalog());

        assertThat(schemeOf(HEADER_CODE)).containsEntry("type", "header").containsEntry("header", "x-goog-api-key");
        assertThat(schemeOf(DEFAULT_CODE)).containsEntry("type", "bearer");

        // Simulate an operator/migration having changed the deployed row: a
        // second seed must not flip it back to the catalog's declared scheme.
        jdbc.update("""
                UPDATE provider_products
                SET auth_scheme = '{"type":"raw","header":"x-operator-override"}'::jsonb
                WHERE product_code = :code
                """, new MapSqlParameterSource("code", HEADER_CODE));

        seedService.seedCatalog(fixtureCatalog());

        assertThat(schemeOf(HEADER_CODE)).containsEntry("type", "raw").containsEntry("header", "x-operator-override");
    }

    private Map<String, Object> schemeOf(String productCode) {
        return jdbc.queryForMap("""
                SELECT auth_scheme ->> 'type' AS type, auth_scheme ->> 'header' AS header
                FROM provider_products WHERE product_code = :code
                """, new MapSqlParameterSource("code", productCode));
    }

    /** Two-product catalog: one declares the header scheme, one omits it. */
    private static ProviderCatalog fixtureCatalog() {
        String json = """
                {
                  "version": 1,
                  "products": [
                    {
                      "id": "auth-scheme-header-payg",
                      "vendor": "auth-scheme-fixture",
                      "displayName": "Auth scheme fixture (header)",
                      "adapterId": "auth-scheme-header-payg",
                      "protocols": ["GEMINI_GENERATE_CONTENT"],
                      "baseUrlTemplate": "https://generativelanguage.googleapis.com",
                      "credentialKind": "API_KEY",
                      "subscriptionKinds": ["PAYG"],
                      "modelCatalogMode": "OFFICIAL_API",
                      "status": "DOCUMENTED",
                      "authScheme": {"type": "header", "header": "x-goog-api-key"}
                    },
                    {
                      "id": "auth-scheme-default-payg",
                      "vendor": "auth-scheme-fixture",
                      "displayName": "Auth scheme fixture (default)",
                      "adapterId": "auth-scheme-default-payg",
                      "protocols": ["OPENAI_COMPATIBLE"],
                      "baseUrlTemplate": "https://example.invalid",
                      "credentialKind": "API_KEY",
                      "subscriptionKinds": ["PAYG"],
                      "modelCatalogMode": "OFFICIAL_API",
                      "status": "DOCUMENTED"
                    }
                  ]
                }
                """;
        byte[] manifest = json.getBytes(StandardCharsets.UTF_8);
        try {
            KeyPair keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(keyPair.getPrivate());
            signer.update(manifest);
            return ProviderCatalog.fromBytes(manifest, signer.sign(), keyPair.getPublic());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build the throwaway signed catalog", e);
        }
    }
}
