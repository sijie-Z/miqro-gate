package com.miqroera.miqrokey.controlplane.config;

import com.miqroera.miqrokey.adapters.catalog.ProviderCatalog;
import com.miqroera.miqrokey.spi.AdapterRegistry;
import com.miqroera.miqrokey.spi.ProtocolFamily;
import com.miqroera.miqrokey.spi.ProviderProductDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Seeds {@code providers} / {@code provider_products} from the signed provider
 * catalog at startup. The catalog is the only trusted source for upstream URLs
 * (CLAUDE.md: all upstream URLs come from compiled adapters or the signed
 * catalog), so products are never hand-entered — the tables are a read-mostly
 * mirror. Idempotent: an existing product code keeps its row and all of its
 * columns except {@code implementation_status}, which is re-derived from the
 * adapter registry on every startup (#735).
 */
@Component
public class CatalogSeedService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CatalogSeedService.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final javax.sql.DataSource dataSource;
    private final AdapterRegistry adapterRegistry;

    public CatalogSeedService(NamedParameterJdbcTemplate jdbc, javax.sql.DataSource dataSource,
            AdapterRegistry adapterRegistry) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.adapterRegistry = adapterRegistry;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (isH2()) {
            // H2 test environments have no Flyway schema; the catalog seed
            // targets PostgreSQL deployments only.
            log.debug("Catalog seed skipped (H2 test database)");
            return;
        }
        try {
            seedCatalog(ProviderCatalog.loadBuiltIn());
        } catch (Exception e) {
            // A broken/missing catalog must not silently pass: the catalog is
            // the trust root for upstream routing.
            throw new IllegalStateException("Failed to seed provider catalog", e);
        }
    }

    /**
     * Seeds one loaded catalog. Package-visible so integration tests can feed a
     * throwaway signed catalog without touching the built-in resources.
     */
    void seedCatalog(ProviderCatalog catalog) {
        List<ProviderProductDefinition> products = catalog.definitions();
        int providers = 0;
        int productsSeeded = 0;
        for (ProviderProductDefinition product : products) {
            if (upsertProvider(product.vendor())) {
                providers++;
            }
            UUID providerId = actualProviderId(product.vendor());
            if (upsertProduct(providerId, product)) {
                productsSeeded++;
            }
        }
        log.info("Catalog seed: {} providers, {} products", providers, productsSeeded);
    }

    private boolean upsertProvider(String slug) {
        return jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version, created_at, updated_at)
                VALUES (:id, :slug, :slug, 'ACTIVE', 0, now(), now())
                ON CONFLICT (slug) DO NOTHING
                """, new MapSqlParameterSource("id", providerId(slug)).addValue("slug", slug)) == 1;
    }

    /**
     * Resolves the row id for a provider slug: the seeded deterministic id
     * normally, or a pre-existing row's id (e.g. from earlier manual setup) so
     * product inserts never violate the FK.
     */
    private UUID actualProviderId(String slug) {
        String id = jdbc.queryForObject("SELECT id::text FROM providers WHERE slug = :slug",
                new MapSqlParameterSource("slug", slug), String.class);
        return id != null ? UUID.fromString(id) : providerId(slug);
    }

    /**
     * Seeds one catalog product.
     *
     * <p>
     * #735: {@code implementation_status} is <em>derived from the registry</em>
     * rather than declared. The manifest's own {@code status} field is only parsed
     * by {@code CatalogManifestValidator} and never consumed, and the manifest is
     * Ed25519-signed, so a hand-written value there would be a claim nobody
     * maintains. The registry is the fact: {@code provider-adapter-contract.md} §7
     * defines {@code IMPLEMENTED} as "fixture and mock contract tests pass", and an
     * adapter is only registered after exactly those tests exist — one adapter per
     * product, see {@code AdapterRegistryFactory}. {@code VERIFIED} requires
     * real-credential evidence (#211) and is therefore never set here; the
     * admission gate and the "持续警告" the contract promises are still **not
     * implemented** (#735), so this column has no runtime effect today — it is what
     * the console shows.
     * </p>
     *
     * <p>
     * The conflict clause converges the status of rows seeded before this change
     * (nothing else writes the column). If an admin-facing status edit is ever
     * added, revisit it — a startup runner must not clobber an operator's decision.
     * </p>
     *
     * <p>
     * {@code auth_scheme} is inserted from the catalog entry but deliberately
     * <b>not</b> re-written on conflict: flipping an existing product's auth scheme
     * at startup could silently change how every stored credential is presented
     * upstream. A catalog addition (e.g. a new Google product) inserts a new row
     * and takes its declared scheme; changing an existing one is an explicit
     * migration/operator action. An entry without {@code authScheme} keeps the
     * historical bearer default.
     * </p>
     */
    private boolean upsertProduct(UUID providerId, ProviderProductDefinition product) {
        String code = product.adapterId();
        String protocols = product.protocols().stream().map(ProtocolFamily::name)
                .collect(Collectors.joining("\",\"", "[\"", "\"]"));
        String baseUrlTemplates = "[{\"url\":\"" + escapeJson(product.baseUrlTemplate().toString()) + "\"}]";
        String authScheme = product.authScheme() == null || product.authScheme().isBlank()
                ? ProviderProductDefinition.DEFAULT_AUTH_SCHEME
                : product.authScheme();
        String implementationStatus = adapterRegistry.findById(code).isPresent() ? "IMPLEMENTED" : "DOCUMENTED";
        return jdbc.update("""
                INSERT INTO provider_products
                    (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                     quota_topology, supported_wire_protocols, base_url_templates, auth_scheme,
                     model_catalog_strategy, implementation_status, balance_authority,
                     trust_tier, tenant_id, status, version, created_at, updated_at)
                VALUES (:id, :providerId, :code, :displayName, 'PAYG', 'SINGLE_SHARED', 'NONE',
                        :protocols::jsonb, :baseUrlTemplates::jsonb, :authScheme::jsonb,
                        :modelCatalogStrategy, :implementationStatus, 'UNAVAILABLE',
                        'OFFICIAL_SIGNED', NULL, 'ACTIVE', 0, now(), now())
                ON CONFLICT (provider_id, product_code)
                    DO UPDATE SET implementation_status = EXCLUDED.implementation_status
                    WHERE provider_products.trust_tier = 'OFFICIAL_SIGNED'
                """,
                new MapSqlParameterSource("id",
                        UUID.nameUUIDFromBytes(("product:" + code).getBytes(StandardCharsets.UTF_8)))
                        .addValue("providerId", providerId).addValue("code", code)
                        .addValue("displayName", product.displayName()).addValue("protocols", protocols)
                        .addValue("baseUrlTemplates", baseUrlTemplates).addValue("authScheme", authScheme)
                        .addValue("modelCatalogStrategy", product.modelCatalogMode().name())
                        .addValue("implementationStatus", implementationStatus)) == 1;
    }

    private boolean isH2() {
        try {
            return dataSource.getConnection().getMetaData().getDatabaseProductName().toLowerCase().contains("h2");
        } catch (Exception e) {
            return false;
        }
    }

    private static UUID providerId(String slug) {
        return UUID.nameUUIDFromBytes(("provider:" + slug).getBytes(StandardCharsets.UTF_8));
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
