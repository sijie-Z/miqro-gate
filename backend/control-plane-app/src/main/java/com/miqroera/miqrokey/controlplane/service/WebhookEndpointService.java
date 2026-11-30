package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.client.UpstreamTargetPin;
import com.miqroera.miqrokey.controlplane.dto.ResourceDependency;
import com.miqroera.miqrokey.domain.crypto.EncryptedSecret;
import com.miqroera.miqrokey.domain.crypto.KeyEncryptionProvider;
import com.miqroera.miqrokey.domain.security.UpstreamTargetValidator;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLParameters;

/**
 * Webhook endpoint management (G4.5, {@code webhook_endpoints} V12): the URL is
 * SSRF-validated at create time (public https only unless the control-plane
 * allowlist extends it), and the signing secret is stored AES-GCM-encrypted
 * (AAD tenant + endpoint) — never in plaintext. Deliveries are signed with
 * HMAC-SHA256 over the payload ({@code X-MiQroKey-Signature:
 * sha256=<hex>}).
 */
@Service
public class WebhookEndpointService {

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    // Column/shape bounds, enforced here rather than only on the console DTOs
    // (#1021):
    // every write path goes through this service, and the second one — the
    // machine-key
    // surface (/api/v1/admin-api/**) — has no DTO constraints of its own. Before
    // this,
    // a null secret reached secret.getBytes(...) and left as a 500 INTERNAL_ERROR.
    private static final int NAME_MAX = 200;
    private static final int URL_MAX = 500;
    private static final int TIMEOUT_MIN_MS = 1000;
    private static final int TIMEOUT_MAX_MS = 600000;

    private final NamedParameterJdbcTemplate jdbc;
    private final KeyEncryptionProvider keyEncryptionProvider;
    private final UpstreamTargetValidator targetValidator;

    private final AuditService auditService;

    public WebhookEndpointService(NamedParameterJdbcTemplate jdbc, KeyEncryptionProvider keyEncryptionProvider,
            @org.springframework.beans.factory.annotation.Qualifier("webhookTargetValidator") UpstreamTargetValidator targetValidator,
            AuditService auditService) {
        this.jdbc = jdbc;
        this.keyEncryptionProvider = keyEncryptionProvider;
        this.targetValidator = targetValidator;
        this.auditService = auditService;
    }

    public WebhookEndpointView create(UUID tenantId, String name, String url, String secret, int timeoutMs,
            AuditContext context) {
        validateName(name);
        validateUrl(url);
        validateUrlLength(url);
        validateSecret(secret);
        validateTimeout(timeoutMs);
        UUID id = UUID.randomUUID();
        // AAD binds the ciphertext to (tenant, endpoint) — the same ids used
        // for decryption at delivery time.
        EncryptedSecret encrypted = keyEncryptionProvider.encrypt(secret.getBytes(StandardCharsets.UTF_8), tenantId,
                id);
        jdbc.update("""
                INSERT INTO webhook_endpoints
                    (id, tenant_id, name, url, secret_encrypted, secret_nonce, secret_key_version, enabled,
                     timeout_ms, version)
                VALUES (:id, :tenantId, :name, :url, :encrypted, :nonce, :keyVersion, TRUE, :timeoutMs, 0)
                """, new MapSqlParameterSource("id", id).addValue("tenantId", tenantId).addValue("name", name)
                .addValue("url", url).addValue("encrypted", encrypted.ciphertext()).addValue("nonce", encrypted.nonce())
                .addValue("keyVersion", encrypted.keyVersion()).addValue("timeoutMs", timeoutMs));
        auditService.record(tenantId, context.actorId(), "WEBHOOK_CREATE", "WEBHOOK", id,
                AuditSummaries.summary(context, "name", AuditSummaries.sanitize(name), "host", hostOf(url)),
                context.requestId());
        return view(get(tenantId, id));
    }

    public List<WebhookEndpointView> list(UUID tenantId) {
        return jdbc.query("SELECT * FROM webhook_endpoints WHERE tenant_id = :tenantId ORDER BY created_at",
                new MapSqlParameterSource("tenantId", tenantId), ROW_MAPPER).stream().map(this::view).toList();
    }

    public WebhookEndpoint get(UUID tenantId, UUID endpointId) {
        List<WebhookEndpoint> found = jdbc.query(
                "SELECT * FROM webhook_endpoints WHERE id = :id AND tenant_id = :tenantId",
                new MapSqlParameterSource("id", endpointId).addValue("tenantId", tenantId), ROW_MAPPER);
        if (found.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "WEBHOOK_NOT_FOUND", "Webhook endpoint not found");
        }
        return found.get(0);
    }

    /** Safe view: the signing secret (ciphertext included) is never returned. */
    public WebhookEndpointView view(WebhookEndpoint endpoint) {
        return new WebhookEndpointView(endpoint.id(), endpoint.tenantId(), endpoint.name(), endpoint.url(),
                endpoint.enabled(), endpoint.timeoutMs(), endpoint.version(), endpoint.createdAt(),
                endpoint.updatedAt());
    }

    /**
     * The write itself. Deliberately private and <b>not</b> {@code @Transactional}:
     * the only caller is {@link #updateView}, which owns the transaction. A public
     * transactional method here was reachable only through a self-call, where the
     * annotation is silently inert — removing the outer annotation later would have
     * dropped the transaction with no compile error and no failing test.
     */
    private WebhookEndpoint update(UUID tenantId, UUID endpointId, String name, Boolean enabled, Integer timeoutMs,
            AuditContext context) {
        if (name != null) {
            validateName(name);
        }
        if (timeoutMs != null) {
            validateTimeout(timeoutMs);
        }
        WebhookEndpoint existing = get(tenantId, endpointId);
        // #475: compare-and-set on the version read above — two concurrent PATCHes
        // used to both commit, the later one re-writing a stale snapshot over the
        // other's committed fields (silent lost update).
        int rows = jdbc.update("""
                UPDATE webhook_endpoints
                SET name = :name, enabled = :enabled, timeout_ms = :timeoutMs, version = version + 1,
                    updated_at = now()
                WHERE id = :id AND tenant_id = :tenantId AND version = :expectedVersion
                """, new MapSqlParameterSource("name", name != null ? name : existing.name())
                .addValue("enabled", enabled != null ? enabled : existing.enabled())
                .addValue("timeoutMs", timeoutMs != null ? timeoutMs : existing.timeoutMs()).addValue("id", endpointId)
                .addValue("tenantId", tenantId).addValue("expectedVersion", existing.version()));
        if (rows != 1) {
            throw new org.springframework.dao.OptimisticLockingFailureException(
                    "Optimistic lock failure: webhook endpoint " + endpointId);
        }
        WebhookEndpoint updated = get(tenantId, endpointId);
        auditService.record(
                tenantId, context.actorId(), "WEBHOOK_UPDATE", "WEBHOOK", endpointId, AuditSummaries.summary(context,
                        "name", AuditSummaries.sanitize(updated.name()), "host", hostOf(updated.url())),
                context.requestId());
        return updated;
    }

    /**
     * Update returning the safe view. This is the only transactional entry point
     * for a webhook edit; the write it calls is private, so the boundary is decided
     * here and nowhere else.
     */
    @Transactional
    public WebhookEndpointView updateView(UUID tenantId, UUID endpointId, String name, Boolean enabled,
            Integer timeoutMs, AuditContext context) {
        return view(update(tenantId, endpointId, name, enabled, timeoutMs, context));
    }

    /**
     * Deletes the endpoint. I21 (Tencent model-API delete semantics): endpoints
     * still referenced by alert rules are NOT silently detached
     * ({@code webhook_endpoint_id} would go null and the rule silently loses its
     * delivery target) — the delete is refused with the rule list until the
     * references are released.
     */
    @Transactional
    public void delete(UUID tenantId, UUID endpointId, AuditContext context) {
        WebhookEndpoint existing = get(tenantId, endpointId);
        // #403: take the row lock before the dependency check. A concurrent
        // alert-rule INSERT holds FOR KEY SHARE (FK) on this row; FOR UPDATE
        // serializes against it, so under READ COMMITTED the check below sees
        // any just-committed reference (409) — or the racing INSERT lands after
        // the delete and fails cleanly on the FK. Without the lock a committed
        // insert could slip past the check into the silent ON DELETE SET NULL
        // detach this method exists to prevent. (A concurrent double delete
        // finds the row gone here and reports 404.)
        List<UUID> locked = jdbc.query(
                "SELECT id FROM webhook_endpoints WHERE id = :id AND tenant_id = :tenantId FOR UPDATE",
                new MapSqlParameterSource("id", endpointId).addValue("tenantId", tenantId),
                (rs, rowNum) -> (UUID) rs.getObject("id"));
        if (locked.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "WEBHOOK_NOT_FOUND", "Webhook endpoint not found");
        }
        // #1335: the blocking check deliberately carries no tenant filter. A rule
        // references an endpoint by id, and before V74 a rule of another tenant
        // could hold that reference: with the filter, exactly that rule fell
        // outside this guard's field of view, and deleting the endpoint silently
        // nulled its webhook_endpoint_id — the silent detach this method exists to
        // prevent. The reported list stays tenant-scoped so the 409 never hands out
        // another tenant's rule names; when every referrer is foreign the response
        // says how many rules block the delete without naming any of them.
        List<AlertRuleReferrer> referrers = jdbc.query("""
                SELECT id, name, enabled, tenant_id FROM alert_rules
                WHERE webhook_endpoint_id = :id
                ORDER BY name
                """, new MapSqlParameterSource("id", endpointId),
                (rs, rowNum) -> new AlertRuleReferrer((UUID) rs.getObject("tenant_id"),
                        new ResourceDependency("ALERT_RULE", (UUID) rs.getObject("id"), rs.getString("name"),
                                rs.getBoolean("enabled") ? "已启用" : "已停用")));
        if (!referrers.isEmpty()) {
            List<ResourceDependency> ownDependents = referrers.stream().filter(r -> r.tenantId().equals(tenantId))
                    .map(AlertRuleReferrer::dependency).toList();
            throw new ResourceInUseException("该 Webhook 端点被 " + referrers.size() + " 条告警规则引用，请先删除或改配这些规则。",
                    ownDependents);
        }
        jdbc.update("DELETE FROM webhook_endpoints WHERE id = :id AND tenant_id = :tenantId",
                new MapSqlParameterSource("id", endpointId).addValue("tenantId", tenantId));
        auditService.record(
                tenantId, context.actorId(), "WEBHOOK_DELETE", "WEBHOOK", endpointId, AuditSummaries.summary(context,
                        "name", AuditSummaries.sanitize(existing.name()), "host", hostOf(existing.url())),
                context.requestId());
    }

    /**
     * One alert rule holding a reference to an endpoint. The tenant rides along
     * only to decide whether the rule's name may be reported back (#1335) — a
     * referring rule of another tenant blocks the delete but is not named.
     */
    private record AlertRuleReferrer(UUID tenantId, ResourceDependency dependency) {
    }

    /**
     * Host-only extraction: the summary must never carry userinfo or query parts.
     */
    private static String hostOf(String url) {
        try {
            return java.net.URI.create(url).getHost();
        } catch (Exception e) {
            return "invalid";
        }
    }

    /** Sends a signed test payload and reports the upstream HTTP status. */
    public TestResult test(UUID tenantId, UUID endpointId) {
        WebhookEndpoint endpoint = get(tenantId, endpointId);
        byte[] payload = ("{\"type\":\"TEST\",\"endpointId\":\"" + endpointId + "\",\"sentAt\":\"" + Instant.now()
                + "\"}").getBytes(StandardCharsets.UTF_8);
        try {
            int status = postSigned(endpoint, payload);
            return new TestResult(status, null);
        } catch (Exception e) {
            return new TestResult(null, truncate(e.getMessage()));
        }
    }

    /** Delivery history for one endpoint. */
    public List<DeliveryAttempt> deliveries(UUID tenantId, UUID endpointId, int limit) {
        return jdbc.query("""
                SELECT * FROM webhook_delivery_attempts
                WHERE tenant_id = :tenantId AND endpoint_id = :endpointId
                ORDER BY created_at DESC LIMIT :limit
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("endpointId", endpointId)
                .addValue("limit", Math.max(1, Math.min(limit, 100))), DELIVERY_ROW_MAPPER);
    }

    // -------------------------------------------------------------------

    /** Decrypted signing secret for delivery; caller clears the array. */
    byte[] secretFor(WebhookEndpoint endpoint) {
        byte[] secret = keyEncryptionProvider.decrypt(
                new EncryptedSecret(endpoint.secretEncrypted(), endpoint.secretNonce(), endpoint.secretKeyVersion()),
                endpoint.tenantId(), endpoint.id());
        return secret;
    }

    /** HMAC-SHA256 over the payload; hex-encoded for the signature header. */
    static String signature(byte[] secret, byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(payload));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC signing failed", e);
        }
    }

    int postSigned(WebhookEndpoint endpoint, byte[] payload) throws Exception {
        byte[] secret = secretFor(endpoint);
        try {
            // Re-validate at delivery time and pin the connection to the
            // validated address (DNS-rebinding TOCTOU defense): a rebinding
            // answer between endpoint creation and delivery must not move the
            // traffic. The validator parses the URL, so a malformed entry is
            // rejected with a generic message that never names the URL — it
            // lands in delivery-attempt error messages and the test-result
            // envelope.
            UpstreamTargetValidator.Resolved target = targetValidator.validateAndResolve(endpoint.url());
            if (!target.allowed()) {
                throw new IllegalStateException("Webhook URL is rejected by the SSRF gate");
            }
            URI url = URI.create(endpoint.url());
            URI pinned = UpstreamTargetPin.pin(url, target.addresses()[0]);
            SSLParameters sslParameters = UpstreamTargetPin.sslParametersFor(url);
            String signature = signature(secret, payload);
            java.net.http.HttpClient.Builder clientBuilder = java.net.http.HttpClient.newBuilder()
                    .followRedirects(java.net.http.HttpClient.Redirect.NEVER);
            if (sslParameters != null) {
                // Keep SNI + certificate identity on the original hostname even
                // though the connection goes to the pinned IP literal.
                clientBuilder.sslParameters(sslParameters);
            }
            var request = java.net.http.HttpRequest.newBuilder(pinned).header("Content-Type", "application/json")
                    .header("X-MiQroKey-Signature", "sha256=" + signature)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(payload))
                    .timeout(java.time.Duration.ofMillis(endpoint.timeoutMs())).build();
            return statusOf(clientBuilder.build(), request, endpoint.timeoutMs());
        } finally {
            java.util.Arrays.fill(secret, (byte) 0);
        }
    }

    /**
     * Sends the request and returns its status, bounding the <em>whole</em> call —
     * reading the response body included — by the endpoint's configured timeout.
     *
     * <p>
     * {@code HttpRequest.timeout(..)} alone bounds only the wait for the response
     * <em>headers</em>: a receiver that answers {@code 200} with a
     * {@code Content-Length} and then stops writing leaves {@code send(..)} blocked
     * on the body, however small the configured timeout is. That is not merely a
     * lost alert — {@link AlertEventDispatcher#attempt} calls this synchronously
     * from {@code @Scheduled} evaluation/retry work on Spring Boot's
     * single-threaded default scheduler, so one stalled receiver would stall every
     * periodic job in the control plane, and because the call never returns the
     * attempt is never recorded and no backoff is armed either. The wait is
     * therefore bounded here, and a stall surfaces as a recorded timeout failure.
     * </p>
     */
    private static int statusOf(java.net.http.HttpClient client, java.net.http.HttpRequest request, int timeoutMs)
            throws Exception {
        var future = client.sendAsync(request, java.net.http.HttpResponse.BodyHandlers.discarding());
        try {
            return future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).statusCode();
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            throw new java.net.http.HttpTimeoutException("Webhook request timed out after " + timeoutMs
                    + " ms: the receiver did not finish its response body");
        } catch (java.util.concurrent.ExecutionException e) {
            // Unwrap, so a header-phase timeout still arrives as the JDK's own
            // HttpTimeoutException and any transport failure as its IOException.
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new IllegalStateException(cause);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new java.io.IOException("Interrupted while awaiting the webhook response", e);
        }
    }

    private void validateUrl(String url) {
        UpstreamTargetValidator.Result result = targetValidator.validate(url);
        if (!result.allowed()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEBHOOK_URL_REJECTED",
                    "The webhook URL is rejected by the SSRF gate (public https only)");
        }
    }

    private static String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }

    /** Public view of an endpoint; carries no secret material. */
    public record WebhookEndpointView(UUID id, UUID tenantId, String name, String url, boolean enabled, int timeoutMs,
            long version, Instant createdAt, Instant updatedAt) {
    }

    public record WebhookEndpoint(UUID id, UUID tenantId, String name, String url, byte[] secretEncrypted,
            byte[] secretNonce, String secretKeyVersion, boolean enabled, int timeoutMs, long version,
            Instant createdAt, Instant updatedAt) {
    }

    public record TestResult(Integer httpStatus, String errorMessage) {
    }

    public record DeliveryAttempt(UUID id, UUID tenantId, UUID eventId, UUID endpointId, int attempt,
            Integer httpStatus, Instant nextRetryAt, String errorMessage, Instant createdAt) {
    }

    private static final RowMapper<WebhookEndpoint> ROW_MAPPER = (rs, rowNum) -> new WebhookEndpoint(
            (UUID) rs.getObject("id"), (UUID) rs.getObject("tenant_id"), rs.getString("name"), rs.getString("url"),
            rs.getBytes("secret_encrypted"), rs.getBytes("secret_nonce"), rs.getString("secret_key_version"),
            rs.getBoolean("enabled"), rs.getInt("timeout_ms"), rs.getLong("version"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at").toInstant() : null);

    private static final RowMapper<DeliveryAttempt> DELIVERY_ROW_MAPPER = (rs, rowNum) -> new DeliveryAttempt(
            (UUID) rs.getObject("id"), (UUID) rs.getObject("tenant_id"), (UUID) rs.getObject("event_id"),
            (UUID) rs.getObject("endpoint_id"), rs.getInt("attempt"), rs.getObject("http_status", Integer.class),
            rs.getTimestamp("next_retry_at") != null ? rs.getTimestamp("next_retry_at").toInstant() : null,
            rs.getString("error_message"), rs.getTimestamp("created_at").toInstant());

    private static void validateName(String name) {
        if (name == null || name.isBlank() || name.length() > NAME_MAX) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEBHOOK_NAME_INVALID", "name 不能为空白，且长度不超过 200 个字符。");
        }
    }

    private static void validateUrlLength(String url) {
        if (url != null && url.length() > URL_MAX) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEBHOOK_URL_REJECTED", "url 长度不超过 500 个字符。");
        }
    }

    private static void validateSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEBHOOK_SECRET_INVALID", "secret 不能为空。");
        }
    }

    private static void validateTimeout(int timeoutMs) {
        if (timeoutMs < TIMEOUT_MIN_MS || timeoutMs > TIMEOUT_MAX_MS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEBHOOK_TIMEOUT_INVALID", "timeoutMs 必须在 1000..600000 之间。");
        }
    }
}
