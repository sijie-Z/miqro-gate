package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.config.CustomCatalogProperties;
import com.miqroera.miqrokey.controlplane.dto.CreateCustomProductRequest;
import com.miqroera.miqrokey.controlplane.dto.ProviderCatalogCapabilitiesView;
import com.miqroera.miqrokey.controlplane.dto.UpdateCustomProductRequest;
import com.miqroera.miqrokey.domain.model.BalanceAuthority;
import com.miqroera.miqrokey.domain.model.BillingMode;
import com.miqroera.miqrokey.domain.model.CredentialTopology;
import com.miqroera.miqrokey.domain.model.ImplementationStatus;
import com.miqroera.miqrokey.domain.model.ProductTrustTier;
import com.miqroera.miqrokey.domain.model.ProviderProduct;
import com.miqroera.miqrokey.domain.model.QuotaTopology;
import com.miqroera.miqrokey.domain.repository.ProviderProductRepository;
import com.miqroera.miqrokey.domain.security.UpstreamTargetValidator;
import com.miqroera.miqrokey.domain.service.AuditService;
import com.miqroera.miqrokey.spi.ProtocolFamily;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Manages ADR-0032 Track 2 ({@code TENANT_CUSTOM}) private upstream endpoints.
 *
 * <p>
 * Security boundaries enforced here:
 * <ul>
 * <li>Deployment kill switch ({@code MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED})
 * defaults to {@code false} and fails closed with
 * {@code 403 CUSTOM_PRODUCTS_DISABLED}.</li>
 * <li>{@code OFFICIAL_SIGNED} rows are permanently immutable — every mutation
 * returns {@code 403 OFFICIAL_PRODUCT_IMMUTABLE}.</li>
 * <li>Product codes must live in the reserved {@code custom:} namespace.</li>
 * <li>Protocols are restricted to the known wire families (ADR-0002: no
 * cross-protocol conversion).</li>
 * <li>Auth schemes allow only {@code bearer} or an explicit whitelisted HTTP
 * header (never URL query parameters).</li>
 * <li>Base URLs are pre-checked with the shared {@link UpstreamTargetValidator}
 * (HTTPS + public IP unless explicitly allow-listed via
 * {@code MIQROKEY_UPSTREAM_ALLOWED_CIDRS}; no {@code userinfo}).</li>
 * <li>All mutations emit hash-chained {@code admin_audit_events} entries and
 * publish an AFTER_COMMIT route snapshot refresh.</li>
 * </ul>
 * </p>
 */
@Service
@EnableConfigurationProperties(CustomCatalogProperties.class)
public class AdminCustomProductService {

    /**
     * Wire protocol families permitted on {@code TENANT_CUSTOM} endpoints (ADR-0032
     * §2).
     */
    public static final List<String> ALLOWED_PROTOCOLS = List.of(ProtocolFamily.ANTHROPIC_MESSAGES.name(),
            ProtocolFamily.OPENAI_CHAT_COMPLETIONS.name(), ProtocolFamily.OPENAI_RESPONSES.name(),
            ProtocolFamily.OPENAI_COMPATIBLE.name(), ProtocolFamily.GEMINI_GENERATE_CONTENT.name());

    private static final Set<String> ALLOWED_PROTOCOL_SET = Set.copyOf(ALLOWED_PROTOCOLS);

    /** Permitted custom auth header names (lowercase, RFC 7230 tokens). */
    private static final Set<String> ALLOWED_AUTH_HEADERS = Set.of("authorization", "x-api-key", "api-key",
            "x-goog-api-key");

    private static final Pattern CUSTOM_CODE_PATTERN = Pattern.compile("^custom:[a-z0-9][a-z0-9._-]{0,55}$");

    private final CustomCatalogProperties properties;
    private final ProviderProductRepository productRepository;
    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;
    private final RouteRefreshPublisher routeRefreshPublisher;
    private final UpstreamTargetValidator targetValidator;
    private final ObjectMapper objectMapper;

    public AdminCustomProductService(CustomCatalogProperties properties, ProviderProductRepository productRepository,
            NamedParameterJdbcTemplate jdbc, AuditService auditService, RouteRefreshPublisher routeRefreshPublisher,
            @Qualifier("controlPlaneTargetValidator") UpstreamTargetValidator targetValidator,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.productRepository = productRepository;
        this.jdbc = jdbc;
        this.auditService = auditService;
        this.routeRefreshPublisher = routeRefreshPublisher;
        this.targetValidator = targetValidator;
        this.objectMapper = objectMapper;
    }

    public ProviderCatalogCapabilitiesView capabilities() {
        return new ProviderCatalogCapabilitiesView(properties.isEnabled(), ALLOWED_PROTOCOLS);
    }

    @Transactional
    public ProviderProduct create(UUID tenantId, UUID adminId, CreateCustomProductRequest req, String requestId) {
        requireEnabled();
        String productCode = normalizeAndValidateCode(req.productCode());
        String displayName = req.displayName().trim();
        if (displayName.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_INVALID", "Display name must not be blank");
        }
        List<String> protocols = validateProtocols(req.supportedWireProtocols());
        String baseUrl = normalizeAndValidateBaseUrl(req.baseUrl());
        String authSchemeJson = buildAuthSchemeJson(req.authSchemeType(), req.authHeaderName());

        UUID providerId = ensureTenantCustomProvider(tenantId);
        UUID productId = UUID.randomUUID();
        Instant now = Instant.now();
        ProviderProduct product = new ProviderProduct(productId, providerId, productCode, displayName, BillingMode.PAYG,
                null, CredentialTopology.SINGLE_SHARED, QuotaTopology.NONE, toJson(protocols),
                toJson(List.of(Map.of("url", baseUrl))), authSchemeJson, "MANUAL", null, BalanceAuthority.UNAVAILABLE,
                ImplementationStatus.DOCUMENTED, "custom", 0, now, now, ProductTrustTier.TENANT_CUSTOM, tenantId,
                "ACTIVE");
        try {
            productRepository.insert(product);
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "CUSTOM_PRODUCT_CODE_TAKEN",
                    "Custom product code already exists for this tenant");
        }

        auditService.record(tenantId, adminId, "CUSTOM_PRODUCT_CREATE", "PROVIDER_PRODUCT", productId,
                AuditSummaries.summary("productCode", productCode, "trustTier", ProductTrustTier.TENANT_CUSTOM.name(),
                        "host", hostOf(baseUrl), "protocols", String.join(",", protocols)),
                requestId);
        routeRefreshPublisher.publishChanged();
        return product;
    }

    @Transactional
    public ProviderProduct update(UUID tenantId, UUID adminId, UUID productId, UpdateCustomProductRequest req,
            String requestId) {
        requireEnabled();
        ProviderProduct existing = requireMutableCustomProduct(tenantId, productId);
        if (existing.version() != req.version()) {
            throw new ApiException(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION",
                    "Product was modified concurrently; reload and retry");
        }

        String displayName = req.displayName() != null && !req.displayName().isBlank()
                ? req.displayName().trim()
                : existing.displayName();
        String baseUrlTemplates = existing.baseUrlTemplates();
        String beforeHost = hostFromTemplates(existing.baseUrlTemplates());
        String afterHost = beforeHost;
        if (req.baseUrl() != null && !req.baseUrl().isBlank()) {
            String normalizedUrl = normalizeAndValidateBaseUrl(req.baseUrl());
            baseUrlTemplates = toJson(List.of(Map.of("url", normalizedUrl)));
            afterHost = hostOf(normalizedUrl);
        }
        String protocolsJson = existing.supportedWireProtocols();
        String afterProtocols = protocolsJson;
        if (req.supportedWireProtocols() != null) {
            List<String> validated = validateProtocols(req.supportedWireProtocols());
            protocolsJson = toJson(validated);
            afterProtocols = String.join(",", validated);
        }
        String authSchemeJson = existing.authScheme();
        if (req.authSchemeType() != null && !req.authSchemeType().isBlank()) {
            authSchemeJson = buildAuthSchemeJson(req.authSchemeType(), req.authHeaderName());
        }

        ProviderProduct updated = new ProviderProduct(existing.id(), existing.providerId(), existing.productCode(),
                displayName, existing.billingMode(), existing.planScope(), existing.credentialTopology(),
                existing.quotaTopology(), protocolsJson, baseUrlTemplates, authSchemeJson,
                existing.modelCatalogStrategy(), existing.planStatusStrategy(), existing.balanceAuthority(),
                existing.implementationStatus(), existing.catalogVersion(), existing.version() + 1,
                existing.createdAt(), Instant.now(), existing.trustTier(), existing.tenantId(), existing.status());
        productRepository.update(updated);

        auditService.record(tenantId, adminId, "CUSTOM_PRODUCT_UPDATE", "PROVIDER_PRODUCT", productId,
                AuditSummaries.summary("productCode", existing.productCode(), "beforeHost", beforeHost, "afterHost",
                        afterHost, "protocols", afterProtocols),
                requestId);
        routeRefreshPublisher.publishChanged();
        return updated;
    }

    @Transactional
    public ProviderProduct setStatus(UUID tenantId, UUID adminId, UUID productId, String status, String requestId) {
        requireEnabled();
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_INVALID", "Invalid status");
        }
        ProviderProduct existing = requireMutableCustomProduct(tenantId, productId);
        if (status.equals(existing.status())) {
            return existing;
        }
        ProviderProduct updated = new ProviderProduct(existing.id(), existing.providerId(), existing.productCode(),
                existing.displayName(), existing.billingMode(), existing.planScope(), existing.credentialTopology(),
                existing.quotaTopology(), existing.supportedWireProtocols(), existing.baseUrlTemplates(),
                existing.authScheme(), existing.modelCatalogStrategy(), existing.planStatusStrategy(),
                existing.balanceAuthority(), existing.implementationStatus(), existing.catalogVersion(),
                existing.version() + 1, existing.createdAt(), Instant.now(), existing.trustTier(), existing.tenantId(),
                status);
        productRepository.update(updated);

        String action = "DISABLED".equals(status) ? "CUSTOM_PRODUCT_DISABLE" : "CUSTOM_PRODUCT_ENABLE";
        auditService.record(tenantId, adminId, action, "PROVIDER_PRODUCT", productId,
                AuditSummaries.summary("productCode", existing.productCode(), "from", existing.status(), "to", status),
                requestId);
        routeRefreshPublisher.publishChanged();
        return updated;
    }

    private void requireEnabled() {
        if (!properties.isEnabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "CUSTOM_PRODUCTS_DISABLED",
                    "Custom provider products are disabled by deployment policy (MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED=false)");
        }
    }

    private ProviderProduct requireMutableCustomProduct(UUID tenantId, UUID productId) {
        ProviderProduct product = productRepository.findById(productId).orElseThrow(
                () -> new ApiException(HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "Provider product not found"));
        if (product.trustTier() == ProductTrustTier.OFFICIAL_SIGNED) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OFFICIAL_PRODUCT_IMMUTABLE",
                    "OFFICIAL_SIGNED provider products are immutable");
        }
        if (!tenantId.equals(product.tenantId())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PRODUCT_NOT_FOUND", "Provider product not found");
        }
        return product;
    }

    private UUID ensureTenantCustomProvider(UUID tenantId) {
        String slug = "custom-" + tenantId;
        UUID deterministicId = UUID.nameUUIDFromBytes(("provider:" + slug).getBytes(StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version, created_at, updated_at)
                VALUES (:id, :slug, 'Custom (Tenant)', 'ACTIVE', 0, now(), now())
                ON CONFLICT (slug) DO NOTHING
                """, new MapSqlParameterSource("id", deterministicId).addValue("slug", slug));
        UUID id = jdbc.queryForObject("SELECT id FROM providers WHERE slug = :slug",
                new MapSqlParameterSource("slug", slug), UUID.class);
        return id != null ? id : deterministicId;
    }

    private String normalizeAndValidateCode(String raw) {
        String code = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!CUSTOM_CODE_PATTERN.matcher(code).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_CODE_INVALID",
                    "productCode must match custom:<slug> (lowercase letters, digits, '.', '_', '-')");
        }
        return code;
    }

    private List<String> validateProtocols(List<String> rawProtocols) {
        if (rawProtocols == null || rawProtocols.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_PROTOCOL_INVALID",
                    "At least one supported wire protocol is required");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String p : rawProtocols) {
            if (p == null || p.isBlank()) {
                continue;
            }
            String upper = p.trim().toUpperCase(Locale.ROOT);
            if (!ALLOWED_PROTOCOL_SET.contains(upper)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_PROTOCOL_INVALID",
                        "Unsupported wire protocol: " + upper);
            }
            normalized.add(upper);
        }
        if (normalized.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_PROTOCOL_INVALID",
                    "At least one supported wire protocol is required");
        }
        return List.copyOf(normalized);
    }

    private String normalizeAndValidateBaseUrl(String raw) {
        String url = raw == null ? "" : raw.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_URL_REJECTED", "Invalid upstream base URL");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_URL_REJECTED",
                    "Base URL must not contain query parameters or fragments");
        }
        UpstreamTargetValidator.Result result = targetValidator.validate(url);
        if (!result.allowed()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_URL_REJECTED",
                    "Upstream base URL rejected by SSRF guard: " + result.reason());
        }
        return url;
    }

    private String buildAuthSchemeJson(String rawType, String rawHeaderName) {
        String type = rawType == null ? "" : rawType.trim().toLowerCase(Locale.ROOT);
        Map<String, String> scheme = new LinkedHashMap<>();
        switch (type) {
            case "bearer" -> scheme.put("type", "bearer");
            case "header" -> {
                String header = rawHeaderName == null ? "" : rawHeaderName.trim().toLowerCase(Locale.ROOT);
                if (!ALLOWED_AUTH_HEADERS.contains(header)) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_AUTH_INVALID",
                            "Header auth must use one of: " + String.join(", ", ALLOWED_AUTH_HEADERS));
                }
                scheme.put("type", "header");
                scheme.put("header", header);
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "CUSTOM_PRODUCT_AUTH_INVALID",
                    "authSchemeType must be 'bearer' or 'header'");
        }
        return toJson(scheme);
    }

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private static String hostOf(String url) {
        try {
            String host = URI.create(url).getHost();
            return host != null ? host : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String hostFromTemplates(String templates) {
        if (templates == null || !templates.contains("\"url\"")) {
            return "";
        }
        try {
            String url = templates.replaceAll(".*\"url\"\\s*:\\s*\"([^\"]+)\".*", "$1");
            return hostOf(url);
        } catch (RuntimeException e) {
            return "";
        }
    }
}
