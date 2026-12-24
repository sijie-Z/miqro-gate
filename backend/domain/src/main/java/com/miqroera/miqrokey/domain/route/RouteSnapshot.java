package com.miqroera.miqrokey.domain.route;

import com.miqroera.miqrokey.domain.crypto.EncryptedSecret;
import com.miqroera.miqrokey.domain.model.McpResiliencePolicy;
import com.miqroera.miqrokey.domain.model.McpService;
import com.miqroera.miqrokey.domain.model.McpToolRetryPolicy;
import com.miqroera.miqrokey.domain.model.RetentionConfig;

import java.time.Instant;
import java.util.Collections;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable, versioned read-only routing snapshot consumed by the gateway hot
 * path.
 *
 * <p>
 * Built periodically (default 30s) from the control-plane database and swapped
 * atomically. The gateway NEVER queries the database on the hot path; it only
 * reads this snapshot. Revocation, rotation, and grant changes take effect
 * within one refresh interval (or immediately when the control plane publishes
 * a {@code pg_notify} route-refresh event).
 * </p>
 *
 * <h2>Lookup semantics</h2>
 * <ul>
 * <li>Keys are indexed by {@code publicKeyId} for O(1) lookup.</li>
 * <li>A key may hold several ACTIVE label bindings (ADR-0018: one per bound
 * project); bindings are indexed by {@code (keyId, projectTag)} and the
 * presented label selects which binding the request routes under.</li>
 * <li>Credentials are indexed by id and carry the upstream base URL, the
 * product's auth scheme, and the ACTIVE version's ciphertext.</li>
 * <li>Model authorization data for {@code /v1/models}: per-key
 * ({@code virtual_key_models}), per-grant
 * ({@code project_provider_grant_models} of ACTIVE grants) and per-product
 * upstream ({@code model_catalog}, ACTIVE rows only — written exclusively from
 * successful official-API fetches, so a failed fetch keeps the last successful
 * catalog). Product codes let the gateway gate products against the signed
 * provider catalog.</li>
 * </ul>
 *
 * <h2>Security</h2> {@code secretDigest} is copied defensively. The snapshot
 * carries ciphertext only — plaintext secrets NEVER enter the snapshot; the hot
 * path decrypts the {@link EncryptedSecret} in memory (AES-256-GCM) per request
 * and zero-fills the plaintext after use.
 */
public record RouteSnapshot(long version, Instant loadedAt, Map<String, KeyRecord> keys,
        Map<UUID, Map<String, BindingRecord>> bindings, Map<UUID, CredentialRecord> credentials,
        Map<UUID, Set<String>> modelsByKeyId, Map<UUID, Set<String>> grantModelsByGrantId,
        Map<UUID, Set<String>> upstreamModelsByProductId, Map<UUID, String> productCodesByProductId,
        Map<UUID, UUID> providerIdsByProductId, Map<UUID, Set<String>> productProtocolsByProductId,
        Map<String, ConsumerRecord> consumersByDigest, Map<String, McpServerRecord> mcpServicesByName,
        Map<UUID, RetentionConfig> retentionByTenant, Map<UUID, UnattributedPolicyRecord> unattributedPoliciesByTenant,
        Map<UUID, Instant> quotaBlockedUsers, Map<UUID, Instant> quotaBlockedProjects,
        Map<UUID, Instant> quotaBlockedKeys, Map<UUID, UUID> customProductTenantsByProductId) {

    /** Compatibility constructor (pre-ADR-0032): no TENANT_CUSTOM products. */
    public RouteSnapshot(long version, Instant loadedAt, Map<String, KeyRecord> keys,
            Map<UUID, Map<String, BindingRecord>> bindings, Map<UUID, CredentialRecord> credentials,
            Map<UUID, Set<String>> modelsByKeyId, Map<UUID, Set<String>> grantModelsByGrantId,
            Map<UUID, Set<String>> upstreamModelsByProductId, Map<UUID, String> productCodesByProductId,
            Map<UUID, UUID> providerIdsByProductId, Map<UUID, Set<String>> productProtocolsByProductId,
            Map<String, ConsumerRecord> consumersByDigest, Map<String, McpServerRecord> mcpServicesByName,
            Map<UUID, RetentionConfig> retentionByTenant,
            Map<UUID, UnattributedPolicyRecord> unattributedPoliciesByTenant, Map<UUID, Instant> quotaBlockedUsers,
            Map<UUID, Instant> quotaBlockedProjects, Map<UUID, Instant> quotaBlockedKeys) {
        this(version, loadedAt, keys, bindings, credentials, modelsByKeyId, grantModelsByGrantId,
                upstreamModelsByProductId, productCodesByProductId, providerIdsByProductId, productProtocolsByProductId,
                consumersByDigest, mcpServicesByName, retentionByTenant, unattributedPoliciesByTenant,
                quotaBlockedUsers, quotaBlockedProjects, quotaBlockedKeys, Map.of());
    }

    /**
     * Tenant-level fallback for requests that cannot be attributed (Spec v1.1 §7.3,
     * #647): route with this credential/product/model scope and account to
     * {@code projectId} (the per-tenant UNATTRIBUTED bucket, a system project). An
     * empty {@code models} set means "every ACTIVE model of the product's upstream
     * catalog".
     */
    public record UnattributedPolicyRecord(UUID tenantId, UUID projectId, UUID credentialId, UUID productId,
            Set<String> models) {
    }

    public RouteSnapshot {
        keys = Map.copyOf(keys);
        bindings = bindings.entrySet().stream().collect(
                java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> Map.copyOf(e.getValue())));
        credentials = Map.copyOf(credentials);
        modelsByKeyId = immutableSets(modelsByKeyId);
        grantModelsByGrantId = immutableSets(grantModelsByGrantId);
        upstreamModelsByProductId = immutableSets(upstreamModelsByProductId);
        quotaBlockedUsers = Map.copyOf(quotaBlockedUsers);
        quotaBlockedProjects = Map.copyOf(quotaBlockedProjects);
        quotaBlockedKeys = Map.copyOf(quotaBlockedKeys);
        productCodesByProductId = Map.copyOf(productCodesByProductId);
        providerIdsByProductId = Map.copyOf(providerIdsByProductId);
        productProtocolsByProductId = copyProductProtocols(productProtocolsByProductId);
        consumersByDigest = Map.copyOf(consumersByDigest);
        mcpServicesByName = Map.copyOf(mcpServicesByName);
        retentionByTenant = Map.copyOf(retentionByTenant);
        unattributedPoliciesByTenant = Map.copyOf(unattributedPoliciesByTenant);
        customProductTenantsByProductId = customProductTenantsByProductId == null
                ? Map.of()
                : Map.copyOf(customProductTenantsByProductId);
    }

    private static Map<UUID, Set<String>> immutableSets(Map<UUID, Set<String>> map) {
        return map.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,
                e -> Collections.unmodifiableSet(Set.copyOf(e.getValue()))));
    }

    /**
     * Defensive copy for {@code productProtocolsByProductId}. Unlike
     * {@link Map#copyOf}, a null value is normalized to the empty set and a null
     * map to an empty map: an undeclared/unknown product must never fail snapshot
     * construction (the accessor contract is "empty, never null").
     */
    private static Map<UUID, Set<String>> copyProductProtocols(Map<UUID, Set<String>> map) {
        if (map == null) {
            return Map.of();
        }
        return map.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,
                e -> e.getValue() == null ? Set.of() : Collections.unmodifiableSet(Set.copyOf(e.getValue()))));
    }

    public static RouteSnapshot empty(long version, Instant loadedAt) {
        return new RouteSnapshot(version, loadedAt, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    /**
     * True when an exceeded REJECT quota rule blocks this user (#684): the
     * control-plane evaluator computed the verdict; the gateway only reads it.
     */
    public boolean quotaBlockedUser(UUID userId) {
        return userId != null && quotaBlockedUsers.containsKey(userId);
    }

    /**
     * When the user's block lifts: the <b>latest</b> current-window end among the
     * blocking rules (the 429's Retry-After). Latest, not earliest: the scope is
     * released only when every blocking rule has lifted (ADR-0029 D2).
     */
    public Instant quotaBlockedUserUntil(UUID userId) {
        return userId == null ? null : quotaBlockedUsers.get(userId);
    }

    /** Same as {@link #quotaBlockedUser(UUID)} for PROJECT-scope rules. */
    public boolean quotaBlockedProject(UUID projectId) {
        return projectId != null && quotaBlockedProjects.containsKey(projectId);
    }

    /** Same as {@link #quotaBlockedUserUntil(UUID)} for PROJECT-scope rules. */
    public Instant quotaBlockedProjectUntil(UUID projectId) {
        return projectId == null ? null : quotaBlockedProjects.get(projectId);
    }

    /**
     * Same as {@link #quotaBlockedUser(UUID)} for VIRTUAL_KEY-scope rules
     * (ADR-0029).
     */
    public boolean quotaBlockedKey(UUID keyId) {
        return keyId != null && quotaBlockedKeys.containsKey(keyId);
    }

    /** Same as {@link #quotaBlockedUserUntil(UUID)} for VIRTUAL_KEY-scope rules. */
    public Instant quotaBlockedKeyUntil(UUID keyId) {
        return keyId == null ? null : quotaBlockedKeys.get(keyId);
    }

    /** The tenant's unattributed-request policy, or null when unconfigured. */
    public UnattributedPolicyRecord unattributedPolicy(UUID tenantId) {
        return unattributedPoliciesByTenant.get(tenantId);
    }

    public KeyRecord key(String publicKeyId) {
        return keys.get(publicKeyId);
    }

    /**
     * The binding a presented label selects, or null when the key has no ACTIVE
     * binding for that label (the caller rejects — uniform 404, no enumeration).
     */
    public BindingRecord binding(UUID keyId, String projectTag) {
        Map<String, BindingRecord> byTag = bindings.get(keyId);
        return byTag == null || projectTag == null ? null : byTag.get(projectTag);
    }

    /**
     * The key's binding for a claimed project id (CAA, Spec v1.1 §4), or null when
     * the key holds no ACTIVE binding for that project. Bindings per key are few;
     * the tag map is scanned linearly.
     */
    public BindingRecord bindingByProject(UUID keyId, UUID projectId) {
        Map<String, BindingRecord> byTag = bindings.get(keyId);
        if (byTag == null || projectId == null) {
            return null;
        }
        for (BindingRecord binding : byTag.values()) {
            if (projectId.equals(binding.projectId())) {
                return binding;
            }
        }
        return null;
    }

    /**
     * The key's only ACTIVE binding when it has exactly one — the SOLE_BINDING
     * fallback of the CAA resolution ladder; null when none or several exist.
     */
    public BindingRecord soleBinding(UUID keyId) {
        Map<String, BindingRecord> byTag = bindings.get(keyId);
        return byTag != null && byTag.size() == 1 ? byTag.values().iterator().next() : null;
    }

    /** Number of ACTIVE bindings of a key (0 when unknown). */
    public int bindingCount(UUID keyId) {
        Map<String, BindingRecord> byTag = bindings.get(keyId);
        return byTag == null ? 0 : byTag.size();
    }

    /**
     * All ACTIVE bindings of a key (empty when unknown). Used by the CAA
     * context-registry endpoint to scope repo mappings to the key's projects.
     */
    public java.util.Collection<BindingRecord> bindingsOf(UUID keyId) {
        Map<String, BindingRecord> byTag = bindings.get(keyId);
        return byTag == null ? java.util.List.of() : byTag.values();
    }

    public CredentialRecord credential(UUID credentialId) {
        return credentials.get(credentialId);
    }

    public Set<String> models(UUID keyId) {
        return modelsByKeyId.getOrDefault(keyId, Set.of());
    }

    /**
     * Models granted to an ACTIVE grant ({@code project_provider_grant_models}).
     */
    public Set<String> grantModels(UUID grantId) {
        return grantModelsByGrantId.getOrDefault(grantId, Set.of());
    }

    /**
     * Upstream models of a product ({@code model_catalog}, ACTIVE rows only). Empty
     * until an official-API fetch has succeeded — never partially populated by a
     * failed fetch.
     */
    public Set<String> upstreamModels(UUID productId) {
        return upstreamModelsByProductId.getOrDefault(productId, Set.of());
    }

    /**
     * The product's code ({@code provider_products.product_code}); null when
     * unknown.
     */
    public String productCode(UUID productId) {
        return productCodesByProductId.get(productId);
    }

    /**
     * The product's owning provider ({@code provider_products.provider_id}); null
     * when unknown. Used by request lifecycle records to keep the full identity
     * chain (tenant → user → key → product → provider → credential) without a
     * database join on the write path.
     */
    public UUID providerId(UUID productId) {
        return providerIdsByProductId.get(productId);
    }

    /**
     * True when {@code productId} is an ACTIVE {@code TENANT_CUSTOM} product owned
     * by {@code tenantId} (ADR-0032). Always false for {@code OFFICIAL_SIGNED},
     * disabled, unknown, or cross-tenant products.
     */
    public boolean isTenantCustomProduct(UUID productId, UUID tenantId) {
        if (productId == null || tenantId == null) {
            return false;
        }
        return tenantId.equals(customProductTenantsByProductId.get(productId));
    }

    /**
     * The wire protocol families the product declares in
     * {@code provider_products.supported_wire_protocols}. Empty when the product is
     * unknown or declares nothing: callers must treat that as "unknown" (the column
     * defaults to {@code '[]'}), never as "supports nothing". Never null.
     */
    public Set<String> productProtocols(UUID productId) {
        return productId == null ? Set.of() : productProtocolsByProductId.getOrDefault(productId, Set.of());
    }

    /**
     * A routing-relevant virtual key. Never holds secret material. {@code grantId}
     * is the key's owning grant ({@code virtual_keys.grant_id}, NOT NULL) and
     * selects its {@link #grantModels(UUID)} set; {@code userId} is the key's owner
     * ({@code virtual_keys.user_id}). {@code cacheInjectionPolicy} is the per-key
     * request-side breakpoint switch (ADR-0023): {@code "OFF"} or
     * {@code "BREAKPOINTS"} — only the latter lets the gateway add
     * {@code cache_control} markers on {@code POST /v1/messages}.
     */
    public record KeyRecord(UUID keyId, UUID tenantId, UUID userId, String publicKeyId, byte[] secretDigest,
            String cachePolicy, String purpose, UUID grantId, java.time.Instant expiresAt,
            String cacheInjectionPolicy) {

        /** The shape every caller had before cache-injection policy existed. */
        public KeyRecord(UUID keyId, UUID tenantId, UUID userId, String publicKeyId, byte[] secretDigest,
                String cachePolicy, String purpose, UUID grantId, java.time.Instant expiresAt) {
            this(keyId, tenantId, userId, publicKeyId, secretDigest, cachePolicy, purpose, grantId, expiresAt, "OFF");
        }

        /** The shape every caller had before expiry existed: never expires. */
        public KeyRecord(UUID keyId, UUID tenantId, UUID userId, String publicKeyId, byte[] secretDigest,
                String cachePolicy, String purpose, UUID grantId) {
            this(keyId, tenantId, userId, publicKeyId, secretDigest, cachePolicy, purpose, grantId, null, "OFF");
        }

        public KeyRecord {
            secretDigest = secretDigest.clone();
            cacheInjectionPolicy = cacheInjectionPolicy == null ? "OFF" : cacheInjectionPolicy;
        }

        /**
         * Whether this key has passed its expiry. Mirrors
         * {@code ConsumerRecord.expiredAt}: the boundary is inclusive, so a key whose
         * expiry equals the current instant is already expired.
         *
         * <p>
         * Evaluated at request time rather than filtered in the loader: the snapshot
         * refreshes on an interval, and filtering there would make a key stop working
         * at an unpredictable moment between refreshes.
         * </p>
         */
        public boolean expiredAt(java.time.Instant now) {
            return expiresAt != null && !now.isBefore(expiresAt);
        }

        @Override
        public byte[] secretDigest() {
            return secretDigest.clone();
        }
    }

    /**
     * One ACTIVE label binding of a key (ADR-0018: a key may hold one per bound
     * project). Resolved by the loader; {@code grantId} is the binding's own grant
     * — credential, product and granted-model scope all derive from it.
     */
    public record BindingRecord(UUID keyId, UUID projectId, String projectTag, UUID credentialId, UUID productId,
            UUID grantId) {
    }

    /**
     * Upstream routing target: base URL and auth scheme resolved from the product
     * catalog, plus the ACTIVE credential version's ciphertext (loaded at refresh
     * time so the hot path never touches the database).
     *
     * <p>
     * {@code authScheme} is the raw jsonb text of the product's {@code auth_scheme}
     * (e.g. {@code {"type":"bearer","header":"authorization"}}).
     * {@code encryptedSecret} is null when the credential has no ACTIVE version —
     * the gateway treats that as an unroutable credential.
     * </p>
     */
    public record CredentialRecord(UUID credentialId, UUID tenantId, UUID productId, String baseUrl, String authScheme,
            EncryptedSecret encryptedSecret, Map<String, URI> baseUrlsByProtocol) {

        public CredentialRecord {
            encryptedSecret = encryptedSecret == null
                    ? null
                    : new EncryptedSecret(encryptedSecret.ciphertext(), encryptedSecret.nonce(),
                            encryptedSecret.keyVersion());
            baseUrlsByProtocol = baseUrlsByProtocol == null ? Map.of() : Map.copyOf(baseUrlsByProtocol);
        }

        /**
         * Per-protocol base URL for the route's negotiated protocol family (protocol
         * family names, e.g. OPENAI_COMPATIBLE); falls back to the single
         * {@code baseUrl} when the product has no protocol-specific templates (G3.x
         * relay wiring).
         */
        public URI baseUrl(String family) {
            URI byProtocol = baseUrlsByProtocol.get(family);
            if (byProtocol != null) {
                return byProtocol;
            }
            return baseUrl != null ? URI.create(baseUrl) : null;
        }

        @Override
        public EncryptedSecret encryptedSecret() {
            return encryptedSecret == null
                    ? null
                    : new EncryptedSecret(encryptedSecret.ciphertext(), encryptedSecret.nonce(),
                            encryptedSecret.keyVersion());
        }
    }

    /**
     * Equality over arrays uses reference semantics; the snapshot is treated as
     * immutable, so this is acceptable. Accessors copy defensively.
     */
    @Override
    public String toString() {
        return "RouteSnapshot[version=" + version + ", loadedAt=" + loadedAt + ", keys=" + keys.size() + ", bindings="
                + bindings.size() + ", credentials=" + credentials.size() + ", models="
                + modelsByKeyId.values().stream().mapToInt(Set::size).sum() + ", grantModels="
                + grantModelsByGrantId.values().stream().mapToInt(Set::size).sum() + ", upstreamModels="
                + upstreamModelsByProductId.values().stream().mapToInt(Set::size).sum() + ", products="
                + productCodesByProductId.size() + ", providers=" + providerIdsByProductId.size() + "]";
    }

    // Explicit equals/hashCode that include arrays by content, without leaking
    // anything sensitive beyond what the records already expose.
    @Override
    public boolean equals(Object o) {
        if (this == o)
            return true;
        if (!(o instanceof RouteSnapshot that))
            return false;
        return version == that.version && loadedAt.equals(that.loadedAt) && keys.equals(that.keys)
                && bindings.equals(that.bindings) && credentials.equals(that.credentials)
                && modelsByKeyId.equals(that.modelsByKeyId) && grantModelsByGrantId.equals(that.grantModelsByGrantId)
                && upstreamModelsByProductId.equals(that.upstreamModelsByProductId)
                && productCodesByProductId.equals(that.productCodesByProductId)
                && providerIdsByProductId.equals(that.providerIdsByProductId)
                && productProtocolsByProductId.equals(that.productProtocolsByProductId)
                && retentionByTenant.equals(that.retentionByTenant) && quotaBlockedUsers.equals(that.quotaBlockedUsers)
                && quotaBlockedProjects.equals(that.quotaBlockedProjects)
                && quotaBlockedKeys.equals(that.quotaBlockedKeys)
                && customProductTenantsByProductId.equals(that.customProductTenantsByProductId);
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(version, loadedAt, keys, bindings, credentials, modelsByKeyId,
                grantModelsByGrantId, upstreamModelsByProductId, productCodesByProductId, providerIdsByProductId,
                productProtocolsByProductId, retentionByTenant, quotaBlockedUsers, quotaBlockedProjects,
                quotaBlockedKeys, customProductTenantsByProductId);
    }

    /** Finds an ACTIVE consumer by its API-key digest (small set, linear scan). */
    /**
     * Consumer by name (#340): the JWT {@code sub} maps here before verification.
     */
    public ConsumerRecord consumerByName(String name) {
        if (name == null) {
            return null;
        }
        for (ConsumerRecord consumer : consumersByDigest.values()) {
            if (name.equals(consumer.name())) {
                return consumer;
            }
        }
        return null;
    }

    public ConsumerRecord consumerByDigest(byte[] digestBytes) {
        for (ConsumerRecord consumer : consumersByDigest.values()) {
            if (java.security.MessageDigest.isEqual(consumer.digest(), digestBytes)) {
                return consumer;
            }
        }
        return null;
    }

    public McpServerRecord mcpService(String name) {
        return mcpServicesByName.get(name);
    }

    /** Compliance-retention switch of the tenant; null/absent = fully off. */
    public RetentionConfig retention(UUID tenantId) {
        return retentionByTenant.get(tenantId);
    }

    /**
     * One external-system consumer (Tencent doc 134890 semantics) — indexed by the
     * SHA-256 hex digest of its API key so the gateway can authenticate MCP callers
     * without storing or decrypting any secret. The capability scope (#316) is null
     * when full; the MCP channel requires {@code mcp:call}.
     */
    public record ConsumerRecord(UUID id, UUID tenantId, String name, byte[] digest,
            java.util.List<String> capabilities, java.time.Instant expiresAt, String jwtPublicKeyPem) {

        /** Legacy constructor: no scope, never expires, no JWT key. */
        public ConsumerRecord(UUID id, UUID tenantId, String name, byte[] digest) {
            this(id, tenantId, name, digest, null, null, null);
        }

        /** Legacy constructor: no expiry, no JWT key. */
        public ConsumerRecord(UUID id, UUID tenantId, String name, byte[] digest, java.util.List<String> capabilities) {
            this(id, tenantId, name, digest, capabilities, null, null);
        }

        /** Legacy constructor: no JWT key (#340 added the PEM for the data plane). */
        public ConsumerRecord(UUID id, UUID tenantId, String name, byte[] digest, java.util.List<String> capabilities,
                java.time.Instant expiresAt) {
            this(id, tenantId, name, digest, capabilities, expiresAt, null);
        }

        public ConsumerRecord {
            digest = digest.clone();
        }

        public byte[] digest() {
            return digest.clone();
        }

        /** Fail-closed channel check. */
        public boolean allows(String capability) {
            return capabilities == null || capabilities.contains(capability);
        }

        /** #322: at/after the expiry the credential is silently rejected. */
        public boolean expiredAt(java.time.Instant now) {
            return expiresAt != null && !now.isBefore(expiresAt);
        }
    }

    /**
     * An MCP service exposed at {@code /mcpservers/<name>/mcp} (Tencent doc
     * 135906): endpoint/transport/status plus its two-level access control (server
     * mode + per-tool overrides, Tencent doc 134890). Only rows that match the
     * loader's ACTIVE filter appear. {@code resilience} is the F12/F13 policy (V30)
     * or null when no policy row exists (everything disabled).
     * {@code upstreamTimeoutMs} is the per-service data-plane attempt budget (I20,
     * doc 135906 "超时时间", default 60000 ms).
     */
    public record McpServerRecord(UUID id, UUID tenantId, String name, String endpoint, String transport, String status,
            String aclMode, Set<UUID> serverConsumerIds, List<McpToolRecord> tools, McpResiliencePolicy resilience,
            String backendAuthMode, com.miqroera.miqrokey.domain.crypto.EncryptedSecret encryptedBackendSecret,
            int upstreamTimeoutMs) {

        /** Legacy constructor: no upstream backend credential, default budget. */
        public McpServerRecord(UUID id, UUID tenantId, String name, String endpoint, String transport, String status,
                String aclMode, Set<UUID> serverConsumerIds, List<McpToolRecord> tools,
                McpResiliencePolicy resilience) {
            this(id, tenantId, name, endpoint, transport, status, aclMode, serverConsumerIds, tools, resilience,
                    "VISITOR", null, McpService.DEFAULT_UPSTREAM_TIMEOUT_MS);
        }

        /** Legacy constructor: per-service upstream budget, no backend credential. */
        public McpServerRecord(UUID id, UUID tenantId, String name, String endpoint, String transport, String status,
                String aclMode, Set<UUID> serverConsumerIds, List<McpToolRecord> tools, McpResiliencePolicy resilience,
                int upstreamTimeoutMs) {
            this(id, tenantId, name, endpoint, transport, status, aclMode, serverConsumerIds, tools, resilience,
                    "VISITOR", null, upstreamTimeoutMs);
        }

        /** Legacy constructor: backend credential, default budget. */
        public McpServerRecord(UUID id, UUID tenantId, String name, String endpoint, String transport, String status,
                String aclMode, Set<UUID> serverConsumerIds, List<McpToolRecord> tools, McpResiliencePolicy resilience,
                String backendAuthMode, com.miqroera.miqrokey.domain.crypto.EncryptedSecret encryptedBackendSecret) {
            this(id, tenantId, name, endpoint, transport, status, aclMode, serverConsumerIds, tools, resilience,
                    backendAuthMode, encryptedBackendSecret, McpService.DEFAULT_UPSTREAM_TIMEOUT_MS);
        }

        public McpServerRecord {
            serverConsumerIds = Set.copyOf(serverConsumerIds);
            tools = List.copyOf(tools);
            if (upstreamTimeoutMs < McpService.MIN_UPSTREAM_TIMEOUT_MS
                    || upstreamTimeoutMs > McpService.MAX_UPSTREAM_TIMEOUT_MS) {
                throw new IllegalArgumentException("upstreamTimeoutMs must be " + McpService.MIN_UPSTREAM_TIMEOUT_MS
                        + ".." + McpService.MAX_UPSTREAM_TIMEOUT_MS);
            }
        }

        public McpToolRecord tool(String toolName) {
            for (McpToolRecord tool : tools) {
                if (tool.toolName().equals(toolName)) {
                    return tool;
                }
            }
            return null;
        }
    }

    /**
     * One tool of an MCP service; overrideMode null means inherit the server rule.
     * {@code method} is the tool's registered HTTP method (V21, default GET) used
     * by the F12 retry idempotency gate.
     */
    public record McpToolRecord(String toolName, String status, String overrideMode, Set<UUID> toolConsumerIds,
            String method, McpToolRetryPolicy retry, boolean cacheableReadOnly, int cacheTtlSeconds) {

        /**
         * Compatibility constructor: no tool-level retry override (#360) or cache
         * policy.
         */
        public McpToolRecord(String toolName, String status, String overrideMode, Set<UUID> toolConsumerIds,
                String method) {
            this(toolName, status, overrideMode, toolConsumerIds, method, null, false, 0);
        }

        /** Compatibility constructor: no read-only cache policy (ADR-0031 D6). */
        public McpToolRecord(String toolName, String status, String overrideMode, Set<UUID> toolConsumerIds,
                String method, McpToolRetryPolicy retry) {
            this(toolName, status, overrideMode, toolConsumerIds, method, retry, false, 0);
        }

        public McpToolRecord {
            toolConsumerIds = Set.copyOf(toolConsumerIds);
        }
    }

}
