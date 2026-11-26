package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.spi.AdapterRegistry;
import com.miqroera.miqrokey.controlplane.client.ProviderClientFactory;
import com.miqroera.miqrokey.controlplane.config.AuthProperties;
import com.miqroera.miqrokey.controlplane.dto.AdminCredentialCreateRequest;
import com.miqroera.miqrokey.controlplane.dto.CredentialDetailView;
import com.miqroera.miqrokey.controlplane.dto.CredentialVersionView;
import com.miqroera.miqrokey.controlplane.dto.CredentialView;
import com.miqroera.miqrokey.controlplane.dto.RotateCredentialRequest;
import com.miqroera.miqrokey.controlplane.dto.ValidateCredentialRequest;
import com.miqroera.miqrokey.controlplane.dto.ValidateCredentialResponse;
import com.miqroera.miqrokey.domain.credential.CredentialSecretValidator;
import com.miqroera.miqrokey.domain.model.ProviderProduct;
import com.miqroera.miqrokey.domain.model.UpstreamSubscription;
import com.miqroera.miqrokey.domain.crypto.CredentialFingerprint;
import com.miqroera.miqrokey.domain.crypto.EncryptedSecret;
import com.miqroera.miqrokey.domain.crypto.KeyEncryptionProvider;
import com.miqroera.miqrokey.domain.model.CredentialStatus;
import com.miqroera.miqrokey.domain.model.CredentialVersionStatus;
import com.miqroera.miqrokey.domain.model.UpstreamCredential;
import com.miqroera.miqrokey.domain.model.UpstreamCredentialVersion;
import com.miqroera.miqrokey.domain.model.UpstreamSubscription;
import com.miqroera.miqrokey.domain.model.User;
import com.miqroera.miqrokey.domain.repository.AgentRepository;
import com.miqroera.miqrokey.domain.repository.UpstreamCredentialRepository;
import com.miqroera.miqrokey.domain.model.UpstreamCredential;
import com.miqroera.miqrokey.domain.repository.ProviderProductRepository;
import com.miqroera.miqrokey.domain.repository.UpstreamCredentialVersionRepository;
import com.miqroera.miqrokey.domain.repository.UpstreamSubscriptionRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Admin lifecycle for upstream credentials (api-contract §5): create, validate,
 * rotate, disable, list and detail.
 *
 * <h2>Security invariants</h2>
 * <ul>
 * <li>Plaintext secrets are accepted only on write inputs and are encrypted
 * (AES-256-GCM, AAD-bound to tenant + credential) before anything is persisted;
 * responses and audit summaries contain only metadata and a masked fingerprint
 * prefix, never the secret.</li>
 * <li>Validation is side-effect free: a test of an unsaved value never writes
 * to the database.</li>
 * <li>Rotation and disable hold the credential row lock
 * ({@code SELECT ... FOR UPDATE}) and demote the current ACTIVE version to
 * DRAINING before inserting the new ACTIVE version, so the partial unique index
 * {@code uq_credential_versions_one_active} never sees two ACTIVE rows and
 * concurrent lifecycle transitions serialize.</li>
 * <li>The drained version keeps decrypting until {@code retiredAt}
 * ({@code miqrokey.credential-drain-grace}); requests that already decrypted
 * the old secret complete, while requests started after the gateway snapshot
 * refresh use the new version (or fail cleanly once a credential is
 * DISABLED).</li>
 * </ul>
 */
@Service
public class AdminCredentialService {

    private static final int FINGERPRINT_PREFIX_BYTES = 8;

    private final UpstreamCredentialRepository credentialRepository;
    private final UpstreamCredentialVersionRepository versionRepository;
    private final UpstreamSubscriptionRepository subscriptionRepository;
    private final KeyEncryptionProvider keyEncryptionProvider;
    private final CredentialSecretValidator secretValidator;
    private final AuditService auditService;
    private final AuthProperties authProperties;
    private final RouteRefreshPublisher routeRefreshPublisher;

    private final AdapterRegistry adapterRegistry;
    private final ProviderClientFactory clientFactory;
    private final ProviderProductRepository productRepository;
    /**
     * Seat-subscription lookups for per-seat credentials (#492); seats have no
     * repository.
     */
    private final NamedParameterJdbcTemplate jdbc;

    /** Agent bindings pin a credential against mutation (#714). */
    private final AgentRepository agentRepository;

    /**
     * The write half of {@code create}/{@code rotate} runs here rather than under
     * {@code @Transactional}, because the connectivity probe that must precede it
     * is blocking HTTP and #728 forbids holding a pooled connection across it.
     */
    private final org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    public AdminCredentialService(UpstreamCredentialRepository credentialRepository,
            UpstreamCredentialVersionRepository versionRepository,
            UpstreamSubscriptionRepository subscriptionRepository, KeyEncryptionProvider keyEncryptionProvider,
            CredentialSecretValidator secretValidator, AuditService auditService, AuthProperties authProperties,
            RouteRefreshPublisher routeRefreshPublisher, AdapterRegistry adapterRegistry,
            ProviderClientFactory clientFactory, ProviderProductRepository productRepository,
            NamedParameterJdbcTemplate jdbc, AgentRepository agentRepository,
            org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.agentRepository = agentRepository;
        this.credentialRepository = credentialRepository;
        this.versionRepository = versionRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.keyEncryptionProvider = keyEncryptionProvider;
        this.secretValidator = secretValidator;
        this.auditService = auditService;
        this.authProperties = authProperties;
        this.routeRefreshPublisher = routeRefreshPublisher;
        this.adapterRegistry = adapterRegistry;
        this.clientFactory = clientFactory;
        this.productRepository = productRepository;
        this.jdbc = jdbc;
        this.transactionTemplate = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    /**
     * Creates a credential with a single ACTIVE version.
     *
     * <p>
     * The candidate secret is verified against the real provider <em>before</em>
     * anything is written (product-requirements §5.3). A credential the provider
     * explicitly rejects is never persisted; an unreachable provider is not treated
     * as a rejection — turning a provider outage into a failed configuration change
     * would leave an operator unable to repair anything during an incident — so
     * that case is written with the failure recorded on the row instead.
     * </p>
     *
     * <p>
     * Deliberately not {@code @Transactional} on the method: the probe is blocking
     * HTTP and #728 forbids holding a pooled connection across it. Only the writes
     * run inside {@link #transactionTemplate}.
     * </p>
     */
    public CredentialView create(User admin, AdminCredentialCreateRequest request, String requestId) {
        UUID tenantId = admin.tenantId();
        UpstreamSubscription subscription = subscriptionRepository.findById(request.subscriptionId())
                .filter(s -> s.tenantId().equals(tenantId)).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
                        "SUBSCRIPTION_NOT_FOUND", "Subscription not found"));
        requireValidSecret(request.secret());
        UUID seatId = request.seatId();
        if (seatId != null && !seatExists(tenantId, subscription.id(), seatId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SEAT_NOT_FOUND", "Seat not found on this subscription");
        }

        ProviderProduct product = productRepository.findById(subscription.providerProductId()).orElse(null);
        ActivationProbe probe = probeCandidate(product, request.secret());
        if (probe.rejected()) {
            throw new ApiException(HttpStatus.CONFLICT, "CREDENTIAL_VERIFICATION_FAILED",
                    "上游拒绝了这把凭证，未写入任何数据：" + probe.message());
        }

        Instant now = Instant.now();
        UUID credentialId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        byte[] fingerprint = CredentialFingerprint.sha256(request.secret());
        EncryptedSecret encrypted = keyEncryptionProvider.encrypt(request.secret().getBytes(StandardCharsets.UTF_8),
                tenantId, credentialId);

        UpstreamCredential pointed = transactionTemplate.execute(status -> {
            // The two FKs between upstream_credentials and
            // upstream_credential_versions are circular (active_version_id <->
            // credential_id), so creation is three steps: insert the credential
            // without an active version, insert the version, then point the
            // credential at it via the optimistic-locked update (version 0 -> 1).
            UpstreamCredential credential = new UpstreamCredential(credentialId, tenantId, subscription.id(), seatId,
                    request.name(), fingerprint, CredentialStatus.ACTIVE, null, now, null, 0L, now, now);
            credentialRepository.insert(credential);
            versionRepository.insert(new UpstreamCredentialVersion(versionId, tenantId, credentialId,
                    encrypted.ciphertext(), encrypted.nonce(), encrypted.keyVersion(), fingerprint,
                    CredentialVersionStatus.ACTIVE, now, null, now));
            UpstreamCredential pointedRow = new UpstreamCredential(credentialId, tenantId, subscription.id(), seatId,
                    request.name(), fingerprint, CredentialStatus.ACTIVE, versionId, probe.validatedAt(),
                    probe.failureText(), 1L, now, now);
            credentialRepository.update(pointedRow);

            auditService.record(tenantId, admin.id(), "CREDENTIAL_CREATE", "UPSTREAM_CREDENTIAL", credentialId,
                    seatId == null
                            ? auditSummary("name", sanitize(request.name()), "subscriptionId", subscription.id())
                            : auditSummary("name", sanitize(request.name()), "subscriptionId", subscription.id(),
                                    "seatId", seatId),
                    requestId);
            return pointedRow;
        });
        routeRefreshPublisher.publishChanged();
        return toView(pointed);
    }

    /**
     * Validates a candidate secret against an existing credential without writing
     * anything. A well-formed secret is compared by SHA-256 fingerprint with the
     * currently active version (no decryption, no plaintext exposure).
     *
     * <p>
     * Deliberately <em>not</em> transactional (#728): the final step probes the
     * real provider (blocking HTTP, up to 10s) and a transaction would pin a pooled
     * connection for its duration. Every step is a point read over unchanging
     * inputs, so no consistency window is lost.
     * </p>
     */
    public ValidateCredentialResponse validate(User admin, UUID credentialId, ValidateCredentialRequest request,
            String requestId) {
        findOwned(credentialId, admin.tenantId());
        CredentialSecretValidator.ValidationResult result = secretValidator.validate(request.secret());
        if (!result.valid()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CREDENTIAL_INVALID", result.reason());
        }
        byte[] fingerprint = CredentialFingerprint.sha256(request.secret());
        UpstreamCredentialVersion active = versionRepository.findActiveByCredentialId(credentialId).orElse(null);
        boolean matchesActive = active != null && MessageDigest.isEqual(active.secretFingerprint(), fingerprint);
        if (!matchesActive) {
            return new ValidateCredentialResponse(false, "与当前生效版本不一致。");
        }
        // The candidate matches the active version; probe the real provider
        // (G4.x wiring: adapter validateCredential over a credential-scoped
        // client). Failures map to UNREACHABLE, never block the check.
        return probeProvider(credentialId, admin.tenantId(), request.secret());
    }

    /**
     * Probes the provider with the candidate secret (the active version's key
     * material). Requires the credential's subscription to resolve a product with a
     * registered adapter and a base URL; anything missing yields
     * {@code NOT_CHECKED}.
     */
    /**
     * Outcome of the pre-activation connectivity probe.
     *
     * <p>
     * {@code REJECTED} is the only verdict that stops an activation: the provider
     * answered and said no, which is the mistyped/expired-key case
     * product-requirements §5.3 exists to catch. {@code UNREACHABLE} and
     * {@code NOT_CHECKED} activate with the outcome recorded on the row — a
     * provider outage must not make it impossible to change a credential during the
     * outage it is meant to repair.
     * </p>
     */
    private record ActivationProbe(String providerStatus, String message, Instant checkedAt) {

        boolean rejected() {
            return "REJECTED".equals(providerStatus);
        }

        /** Timestamp to persist as {@code last_validated_at}, or null if unverified. */
        Instant validatedAt() {
            return checkedAt;
        }

        /** Text to persist as {@code last_validation_error}, or null on success. */
        String failureText() {
            return "VALID".equals(providerStatus) || "NOT_CHECKED".equals(providerStatus)
                    ? null
                    : providerStatus + ": " + (message == null ? "unknown" : message);
        }
    }

    /**
     * Probes a candidate secret against the product's real provider. Blocking HTTP
     * — callers must not hold a transaction. Never throws: every failure becomes a
     * verdict, so the caller decides whether it blocks the activation.
     */
    private ActivationProbe probeCandidate(ProviderProduct product, String secret) {
        if (product == null) {
            return new ActivationProbe("NOT_CHECKED", null, null);
        }
        var adapter = adapterRegistry.findById(product.productCode()).orElse(null);
        URI baseUrl = firstBaseUrl(product.baseUrlTemplates());
        if (adapter == null || baseUrl == null) {
            return new ActivationProbe("NOT_CHECKED", null, null);
        }
        try {
            // Credentials encrypt their secret; the probe is the one place that sends
            // the plaintext, and only to the product's own compiled-in base URL.
            var client = clientFactory.create(baseUrl, "Authorization", "Bearer " + secret);
            var check = adapter.validateCredential(client).block(Duration.ofSeconds(10));
            if (check == null) {
                return new ActivationProbe("UNREACHABLE", "上游探测超时", null);
            }
            return check.valid()
                    ? new ActivationProbe("VALID", null, check.checkedAt())
                    : new ActivationProbe("REJECTED", check.message(), check.checkedAt());
        } catch (Exception e) {
            return new ActivationProbe("UNREACHABLE", "上游调用失败", null);
        }
    }

    private ValidateCredentialResponse probeProvider(UUID credentialId, UUID tenantId, String secret) {
        try {
            UpstreamCredential credential = credentialRepository.findById(credentialId).orElse(null);
            if (credential == null) {
                return new ValidateCredentialResponse(true, null, "NOT_CHECKED", null, null);
            }
            UpstreamSubscription subscription = subscriptionRepository.findById(credential.subscriptionId())
                    .filter(s -> s.tenantId().equals(tenantId)).orElse(null);
            if (subscription == null) {
                return new ValidateCredentialResponse(true, null, "NOT_CHECKED", null, null);
            }
            ProviderProduct product = productRepository.findById(subscription.providerProductId()).orElse(null);
            if (product == null) {
                return new ValidateCredentialResponse(true, null, "NOT_CHECKED", null, null);
            }
            var adapter = adapterRegistry.findById(product.productCode()).orElse(null);
            URI baseUrl = firstBaseUrl(product.baseUrlTemplates());
            if (adapter == null || baseUrl == null) {
                return new ValidateCredentialResponse(true, null, "NOT_CHECKED", null, null);
            }
            var client = clientFactory.create(baseUrl, "Authorization", "Bearer " + secret);
            var check = adapter.validateCredential(client).block(Duration.ofSeconds(10));
            if (check == null) {
                return new ValidateCredentialResponse(true, null, "UNREACHABLE", "上游探测超时", Instant.now());
            }
            if (check.valid()) {
                return new ValidateCredentialResponse(true, null, "VALID", null, check.checkedAt());
            }
            return new ValidateCredentialResponse(true, null, "REJECTED", check.message(), check.checkedAt());
        } catch (Exception e) {
            return new ValidateCredentialResponse(true, null, "UNREACHABLE", "上游调用失败", Instant.now());
        }
    }

    private static URI firstBaseUrl(String baseUrlTemplates) {
        if (baseUrlTemplates == null || baseUrlTemplates.isBlank()) {
            return null;
        }
        try {
            var node = new tools.jackson.databind.ObjectMapper().readTree(baseUrlTemplates);
            if (node.isArray() && !node.isEmpty()) {
                String url = node.get(0).path("url").asText(null);
                return url != null ? URI.create(url) : null;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    /**
     * Atomic rotation. The candidate secret is verified against the real provider
     * <em>before</em> the switch (product-requirements §5.3): a secret the provider
     * explicitly rejects never becomes ACTIVE, so a mistyped key cannot silently
     * break every Virtual Key bound to this credential. An unreachable provider is
     * not a rejection — it activates with the failure recorded on the row, so an
     * operator can still change a credential during the outage they are repairing.
     *
     * <p>
     * The probe is blocking HTTP and therefore runs outside the transaction (#728);
     * only the locked read-modify-write runs inside {@link #transactionTemplate}.
     * The row is re-read {@code FOR UPDATE} there, so the status and agent-binding
     * checks are repeated against current state.
     * </p>
     *
     * <p>
     * The version lifecycle: versions whose grace already elapsed are retired, the
     * current ACTIVE version is demoted to DRAINING (retiredAt = now + drain
     * grace), and a new ACTIVE version is inserted.
     * </p>
     */
    public CredentialView rotate(User admin, UUID credentialId, RotateCredentialRequest request, String requestId) {
        UUID tenantId = admin.tenantId();
        // Cheapest gate first, and DB-free: a malformed secret is rejected before any
        // read, so it can never be mistaken for a missing credential.
        requireValidSecret(request.secret());
        // Unlocked pre-read purely to learn what to probe (product → adapter → base
        // URL). A miss is not an error here: the locked read below is authoritative
        // and throws CREDENTIAL_NOT_FOUND with the same code.
        UpstreamCredential pre = credentialRepository.findById(credentialId).filter(c -> c.tenantId().equals(tenantId))
                .orElse(null);
        if (pre != null) {
            if (pre.status() != CredentialStatus.ACTIVE) {
                throw new ApiException(HttpStatus.CONFLICT, "CREDENTIAL_NOT_ROTATABLE", "只有 ACTIVE 状态的凭证可以轮换。");
            }
            requireNotReferencedByAgent(tenantId, credentialId, "轮换");
            UpstreamSubscription subscription = subscriptionRepository.findById(pre.subscriptionId()).orElse(null);
            ProviderProduct product = subscription == null
                    ? null
                    : productRepository.findById(subscription.providerProductId()).orElse(null);
            ActivationProbe probe = probeCandidate(product, request.secret());
            if (probe.rejected()) {
                throw new ApiException(HttpStatus.CONFLICT, "CREDENTIAL_VERIFICATION_FAILED",
                        "上游拒绝了这把凭证，未执行轮换：" + probe.message());
            }
            return rotateInTransaction(admin, credentialId, tenantId, request, requestId, probe);
        }
        return rotateInTransaction(admin, credentialId, tenantId, request, requestId,
                new ActivationProbe("NOT_CHECKED", null, null));
    }

    private CredentialView rotateInTransaction(User admin, UUID credentialId, UUID tenantId,
            RotateCredentialRequest request, String requestId, ActivationProbe probe) {
        Instant now = Instant.now();
        UUID versionId = UUID.randomUUID();
        Instant graceEnd = now.plus(authProperties.getCredentialDrainGrace());

        UpstreamCredential updated = transactionTemplate.execute(status -> {
            UpstreamCredential credential = findOwnedForUpdate(credentialId, tenantId);
            if (credential.status() != CredentialStatus.ACTIVE) {
                throw new ApiException(HttpStatus.CONFLICT, "CREDENTIAL_NOT_ROTATABLE", "只有 ACTIVE 状态的凭证可以轮换。");
            }
            requireNotReferencedByAgent(tenantId, credentialId, "轮换");

            // Encrypt only after every gate has passed: a rejected rotation must not
            // do the work of accepting one.
            byte[] fingerprint = CredentialFingerprint.sha256(request.secret());
            EncryptedSecret encrypted = keyEncryptionProvider.encrypt(request.secret().getBytes(StandardCharsets.UTF_8),
                    tenantId, credentialId);

            retireExpiredVersions(credentialId, now);
            // Demote before insert: uq_credential_versions_one_active allows at most
            // one ACTIVE version per credential.
            versionRepository.findActiveByCredentialId(credentialId)
                    .ifPresent(active -> versionRepository.update(demote(active, graceEnd)));

            versionRepository.insert(new UpstreamCredentialVersion(versionId, tenantId, credentialId,
                    encrypted.ciphertext(), encrypted.nonce(), encrypted.keyVersion(), fingerprint,
                    CredentialVersionStatus.ACTIVE, now, null, now));

            UpstreamCredential row = new UpstreamCredential(credential.id(), credential.tenantId(),
                    credential.subscriptionId(), credential.seatId(), credential.credentialName(), fingerprint,
                    CredentialStatus.ACTIVE, versionId, probe.validatedAt(), probe.failureText(),
                    credential.version() + 1, credential.createdAt(), now);
            credentialRepository.update(row);

            auditService.record(tenantId, admin.id(), "CREDENTIAL_ROTATE", "UPSTREAM_CREDENTIAL", credentialId,
                    auditSummary("version", versionId), requestId);
            return row;
        });
        routeRefreshPublisher.publishChanged();
        return toView(updated);
    }

    /**
     * Disables a credential. The current ACTIVE version is drained (grace window)
     * and the credential stops appearing in the gateway route snapshot, so new
     * requests fail cleanly while in-flight ones complete.
     */
    @Transactional
    public void disable(User admin, UUID credentialId, String requestId) {
        UUID tenantId = admin.tenantId();
        UpstreamCredential credential = findOwnedForUpdate(credentialId, tenantId);
        if (credential.status() == CredentialStatus.DISABLED || credential.status() == CredentialStatus.INVALID) {
            throw new ApiException(HttpStatus.CONFLICT, "CREDENTIAL_NOT_DISABLEABLE",
                    "凭证当前状态为 " + credential.status() + "，无需停用。");
        }
        requireNotReferencedByAgent(tenantId, credentialId, "停用");
        Instant now = Instant.now();
        retireExpiredVersions(credentialId, now);
        versionRepository.findActiveByCredentialId(credentialId).ifPresent(
                active -> versionRepository.update(demote(active, now.plus(authProperties.getCredentialDrainGrace()))));

        UpstreamCredential updated = new UpstreamCredential(credential.id(), credential.tenantId(),
                credential.subscriptionId(), credential.seatId(), credential.credentialName(),
                credential.secretFingerprint(), CredentialStatus.DISABLED, credential.activeVersionId(),
                credential.lastValidatedAt(), credential.lastValidationError(), credential.version() + 1,
                credential.createdAt(), now);
        credentialRepository.update(updated);

        auditService.record(tenantId, admin.id(), "CREDENTIAL_DISABLE", "UPSTREAM_CREDENTIAL", credentialId,
                auditSummary("status", "DISABLED"), requestId);
        routeRefreshPublisher.publishChanged();
    }

    /** Lists all credentials in the caller's tenant. */
    @Transactional(readOnly = true)
    public List<CredentialView> list(User admin) {
        // Single tenant in v1: list everything, but scope by tenant for safety.
        return credentialRepository.findAllByTenantId(admin.tenantId()).stream().map(this::toView).toList();
    }

    /** Credential metadata plus the full version history (newest first). */
    @Transactional(readOnly = true)
    public CredentialDetailView detail(User admin, UUID credentialId) {
        UpstreamCredential credential = findOwned(credentialId, admin.tenantId());
        List<CredentialVersionView> versions = versionRepository.findAllByCredentialId(credentialId).stream()
                .map(this::toVersionView).toList();
        return new CredentialDetailView(toView(credential), versions);
    }

    // ------------------------------------------------------------------

    private UpstreamCredential findOwned(UUID credentialId, UUID tenantId) {
        return credentialRepository.findById(credentialId).filter(c -> c.tenantId().equals(tenantId)).orElseThrow(
                () -> new ApiException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND", "Credential not found"));
    }

    private UpstreamCredential findOwnedForUpdate(UUID credentialId, UUID tenantId) {
        return credentialRepository.findByIdForUpdate(credentialId).filter(c -> c.tenantId().equals(tenantId))
                .orElseThrow(
                        () -> new ApiException(HttpStatus.NOT_FOUND, "CREDENTIAL_NOT_FOUND", "Credential not found"));
    }

    /**
     * #714: while an ACTIVE agent binds the credential, the credential is an
     * immutable identity — its secret cannot be rotated and it cannot be disabled
     * (which would drop it from the routing snapshot under the agent's feet).
     * Disabling the agent releases the reference.
     */
    private void requireNotReferencedByAgent(UUID tenantId, UUID credentialId, String action) {
        agentRepository.findActiveByCredentialId(tenantId, credentialId).ifPresent(agent -> {
            throw new ApiException(HttpStatus.CONFLICT, "CREDENTIAL_REFERENCED_BY_AGENT",
                    "凭证已被 Agent「" + agent.name() + "」引用，不能" + action + "；请先停用该 Agent。");
        });
    }

    private void requireValidSecret(String secret) {
        CredentialSecretValidator.ValidationResult result = secretValidator.validate(secret);
        if (!result.valid()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CREDENTIAL_INVALID", result.reason());
        }
    }

    /** Lazily retires DRAINING versions whose grace window already elapsed. */
    private void retireExpiredVersions(UUID credentialId, Instant now) {
        for (UpstreamCredentialVersion v : versionRepository.findAllByCredentialId(credentialId)) {
            if (v.status() == CredentialVersionStatus.DRAINING && v.retiredAt() != null
                    && !v.retiredAt().isAfter(now)) {
                versionRepository.update(new UpstreamCredentialVersion(v.id(), v.tenantId(), v.credentialId(),
                        v.encryptedSecret(), v.nonce(), v.encryptionKeyVersion(), v.secretFingerprint(),
                        CredentialVersionStatus.RETIRED, v.validFrom(), v.retiredAt(), v.createdAt()));
            }
        }
    }

    private UpstreamCredentialVersion demote(UpstreamCredentialVersion v, Instant retiredAt) {
        return new UpstreamCredentialVersion(v.id(), v.tenantId(), v.credentialId(), v.encryptedSecret(), v.nonce(),
                v.encryptionKeyVersion(), v.secretFingerprint(), CredentialVersionStatus.DRAINING, v.validFrom(),
                retiredAt, v.createdAt());
    }

    private CredentialView toView(UpstreamCredential c) {
        return new CredentialView(c.id(), c.credentialName(), c.subscriptionId(), c.seatId(), c.status().name(),
                c.activeVersionId(), CredentialFingerprint.hexPrefix(c.secretFingerprint(), FINGERPRINT_PREFIX_BYTES),
                c.lastValidatedAt(), c.lastValidationError(), c.version(), c.createdAt(), c.updatedAt());
    }

    private boolean seatExists(UUID tenantId, UUID subscriptionId, UUID seatId) {
        Integer matches = jdbc.queryForObject("""
                SELECT count(*) FROM plan_seats
                WHERE tenant_id = :tenantId AND upstream_subscription_id = :subscriptionId AND id = :seatId
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("subscriptionId", subscriptionId)
                .addValue("seatId", seatId), Integer.class);
        return matches != null && matches > 0;
    }

    private CredentialVersionView toVersionView(UpstreamCredentialVersion v) {
        return new CredentialVersionView(v.id(), v.status().name(), v.encryptionKeyVersion(),
                CredentialFingerprint.hexPrefix(v.secretFingerprint(), FINGERPRINT_PREFIX_BYTES), v.validFrom(),
                v.retiredAt(), v.createdAt());
    }

    private static String sanitize(String value) {
        return value == null ? "" : value.replace('"', '\'').replace('\n', ' ').replace('\r', ' ');
    }

    /**
     * Builds a valid JSON document for the {@code change_summary} jsonb column; the
     * admin_audit_events insert casts the summary to jsonb, so plain-text summaries
     * would fail with "invalid input syntax for type json".
     */
    private static String auditSummary(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(kv[i]).append("\":");
            Object v = kv[i + 1];
            if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else {
                sb.append('"').append(escapeJson(String.valueOf(v))).append('"');
            }
        }
        return sb.append('}').toString();
    }

    /**
     * #1382: delegates to the one escaper instead of re-implementing it. The
     * hand-rolled version here covered only the three short escapes, so any other
     * control character reached the {@code ::jsonb} round-trip in
     * {@code AuditServiceImpl} raw and aborted the whole {@code @Transactional}
     * write with no audit row.
     */
    private static String escapeJson(String s) {
        return AuditSummaries.escapeJson(s);
    }
}
