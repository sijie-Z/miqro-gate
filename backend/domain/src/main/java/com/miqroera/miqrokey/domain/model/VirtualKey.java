package com.miqroera.miqrokey.domain.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A Virtual Key that end users present to the Gateway. One key is fixedly bound
 * to one user, one project, one provider product (via grant), one upstream
 * credential, and one purpose.
 *
 * <p>
 * No plaintext key is stored. Only the public_key_id (for lookup) and
 * secret_digest (HMAC-SHA-256) are persisted. The full key is displayed exactly
 * once at creation time.
 * </p>
 *
 * <p>
 * {@code cachePolicy} is the per-key opt-in for response caching (ADR-0009):
 * {@code "DISABLED"} (default) or {@code "ENABLED"}. The gateway only serves
 * cached responses for keys that opted in.
 * </p>
 *
 * <p>
 * {@code expiresAt} is an optional hard expiry: {@code null} means the key
 * never expires, which is every row that existed before this column.
 * Authentication fails at or after that instant. It is deliberately <b>not</b>
 * a status value — "expired" is derived from this timestamp and the current
 * clock, so no scheduled job has to write status and there is no window where
 * the snapshot and the table disagree about it.
 * </p>
 *
 * <p>
 * {@code cacheInjectionPolicy} is the per-key opt-in for request-side prompt
 * cache orchestration (ADR-0023 + ADR-0031 D4, the explicit transparent-proxy
 * exception): {@code "OFF"} (default), {@code "BREAKPOINTS"} (Anthropic 5m),
 * {@code "BREAKPOINTS_1H"} (Anthropic 1h + string system adaptation),
 * {@code "OPENAI_CACHE_KEY"} (OpenAI {@code prompt_cache_key}), or
 * {@code "FULL_1H"} (both). {@code OFF} forwards bytes untouched.
 * </p>
 */
public record VirtualKey(UUID id, UUID tenantId, String publicKeyId, byte[] secretDigest, String displayPrefix,
        String lastFour, UUID userId, UUID projectId, UUID grantId, UUID upstreamCredentialId,
        VirtualKeyPurpose purpose, String name, String cachePolicy, VirtualKeyStatus status, Instant createdAt,
        Instant lastUsedAt, Instant revokedAt, UUID replacedByKeyId, long version, Instant expiresAt,
        String cacheInjectionPolicy) {

    /** The shape every caller had before cache-injection policy existed. */
    public VirtualKey(UUID id, UUID tenantId, String publicKeyId, byte[] secretDigest, String displayPrefix,
            String lastFour, UUID userId, UUID projectId, UUID grantId, UUID upstreamCredentialId,
            VirtualKeyPurpose purpose, String name, String cachePolicy, VirtualKeyStatus status, Instant createdAt,
            Instant lastUsedAt, Instant revokedAt, UUID replacedByKeyId, long version, Instant expiresAt) {
        this(id, tenantId, publicKeyId, secretDigest, displayPrefix, lastFour, userId, projectId, grantId,
                upstreamCredentialId, purpose, name, cachePolicy, status, createdAt, lastUsedAt, revokedAt,
                replacedByKeyId, version, expiresAt, "OFF");
    }

    /** The shape every caller had before expiry existed: never expires. */
    public VirtualKey(UUID id, UUID tenantId, String publicKeyId, byte[] secretDigest, String displayPrefix,
            String lastFour, UUID userId, UUID projectId, UUID grantId, UUID upstreamCredentialId,
            VirtualKeyPurpose purpose, String name, String cachePolicy, VirtualKeyStatus status, Instant createdAt,
            Instant lastUsedAt, Instant revokedAt, UUID replacedByKeyId, long version) {
        this(id, tenantId, publicKeyId, secretDigest, displayPrefix, lastFour, userId, projectId, grantId,
                upstreamCredentialId, purpose, name, cachePolicy, status, createdAt, lastUsedAt, revokedAt,
                replacedByKeyId, version, null, "OFF");
    }

    public VirtualKey {
        secretDigest = secretDigest.clone();
        cacheInjectionPolicy = cacheInjectionPolicy == null ? "OFF" : cacheInjectionPolicy;
    }

    @Override
    public byte[] secretDigest() {
        return secretDigest.clone();
    }

    /**
     * Whether this key has passed its expiry. The boundary is inclusive: a key
     * whose {@code expiresAt} equals {@code now} is expired, which is what "valid
     * until T" means to an operator reading the field.
     */
    public boolean expiredAt(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
