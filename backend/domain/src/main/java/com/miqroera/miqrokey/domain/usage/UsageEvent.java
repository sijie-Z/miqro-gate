package com.miqroera.miqrokey.domain.usage;

import java.time.Instant;
import java.util.UUID;

/**
 * One tiered usage fact. Written asynchronously by the gateway through the
 * bounded event bus and persisted by {@code INSERT ... ON CONFLICT DO NOTHING}
 * on {@code (tenant_id, provider_request_id)} for idempotency.
 *
 * <h2>Row semantics by cache level</h2>
 * <ul>
 * <li>{@code UPSTREAM} — full row with observed tokens and the upstream request
 * id (e.g. {@code chatcmpl-...}).</li>
 * <li>{@code COALESCED} — same shape as UPSTREAM (leader's tokens), but
 * {@code providerRequestId} is null so multiple merged rows never
 * conflict.</li>
 * <li>{@code L1_HIT} / {@code L2_HIT} — not written to this table; counted in
 * {@link CacheHitEvent}.</li>
 * </ul>
 *
 * <p>
 * Never carries prompt, code, tool payloads, or model content. {@code clientIp}
 * is the calling-party network address (transport peer, or the rightmost
 * non-trusted X-Forwarded-For hop behind a configured trusted proxy) — recorded
 * for abuse forensics, nullable when unresolvable.
 * </p>
 */
public record UsageEvent(UUID id, UUID tenantId, String providerRequestId, UUID virtualKeyId, UUID projectId,
        UUID providerProductId, UUID credentialId, String modelId, CacheLevel cacheLevel, TokenBucket tokens,
        Long latencyMs, Integer upstreamStatusCode, byte[] cacheKey, boolean isComplete, boolean usageMissing,
        String gatewayRequestId, Instant occurredAt, String clientIp, ContextAttribution attribution,
        CacheBustFingerprints fingerprints) {

    /** Compatibility constructor (pre-ADR-0031 D3): no cache-bust fingerprints. */
    public UsageEvent(UUID id, UUID tenantId, String providerRequestId, UUID virtualKeyId, UUID projectId,
            UUID providerProductId, UUID credentialId, String modelId, CacheLevel cacheLevel, TokenBucket tokens,
            Long latencyMs, Integer upstreamStatusCode, byte[] cacheKey, boolean isComplete, boolean usageMissing,
            String gatewayRequestId, Instant occurredAt, String clientIp, ContextAttribution attribution) {
        this(id, tenantId, providerRequestId, virtualKeyId, projectId, providerProductId, credentialId, modelId,
                cacheLevel, tokens, latencyMs, upstreamStatusCode, cacheKey, isComplete, usageMissing, gatewayRequestId,
                occurredAt, clientIp, attribution, null);
    }

    /**
     * CAA per-request attribution metadata (Spec v1.1 §7.1): the client's CLAIMS
     * kept for audit plus the server's resolution status. Null when the request
     * carried no context information.
     *
     * <p>
     * {@code resolutionCandidates} is the number of ACTIVE bindings the key held
     * when the ladder ran (#1139): 1 means there was nothing to choose from — the
     * suffix merely matched it — and &gt;1 means the ruling really selected among
     * candidates. Null only for rows written before V72 (and for legacy fixture
     * shapes): unknown, never guessed. A count, deliberately not the binding
     * details.
     * </p>
     *
     * <p>
     * {@code claimStatus} is the client's own verdict on whether its context was
     * resolved ({@code X-Miqro-Claim-Status}: {@code RESOLVED} / {@code
     * AMBIGUOUS} / {@code UNATTRIBUTED}, resolver-allowlisted). The resolver parsed
     * it into {@code ResolvedContext.claimStatus} from the start, but the value
     * went nowhere — no column, no consumer — so a {@code POLICY_ROUTED} row could
     * not tell 「证据打架」 (the client saw ambiguity, sent no Project-Id) from 「完全无线索」
     * (the client had nothing to claim at all). With the column (#1426, V78) the
     * external review's Q4 requirement — the two unattributed buckets must be
     * countable separately — is met in SQL and in the records API. A claim, never
     * an authority: {@code
     * resolutionStatus} remains the server's ruling; {@code claimStatus} is what
     * the client said it saw. {@code null} = the header was not sent (or a row
     * written before V78).
     * </p>
     *
     * <p>
     * {@code bindingTag} is the resolved binding's project tag. It has no
     * {@code usage_event} column: it is carried here for the audit evidence row
     * ({@code request_context_evidence}, Spec v1.1 §7.2), which records it as the
     * {@code suffix} evidence value when {@code resolutionStatus} is
     * {@code RESOLVED_SUFFIX} — the binding index is keyed by project tag, so for
     * that status it is exactly the tag the client presented in the key. Null for
     * the policy-synthesized binding.
     * </p>
     */
    public record ContextAttribution(String sessionId, UUID activityId, UUID claimedProjectId, String resolutionStatus,
            Integer resolutionCandidates, String claimSource, String claimConfidence, String claimStatus,
            String bindingTag) {
    }

    public UsageEvent {
        cacheKey = cacheKey != null ? cacheKey.clone() : null;
    }

    @Override
    public byte[] cacheKey() {
        return cacheKey != null ? cacheKey.clone() : null;
    }

    /**
     * Does not expose token counts or keys in logs beyond safe metadata.
     */
    @Override
    public String toString() {
        return "UsageEvent[cacheLevel=" + cacheLevel + ", model=" + modelId + ", complete=" + isComplete
                + ", usageMissing=" + usageMissing + ", providerRequestIdPresent=" + (providerRequestId != null) + "]";
    }
}
