package com.miqroera.miqrokey.controlplane.dto;

import com.miqroera.miqrokey.domain.model.VirtualKeyPurpose;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Self-service Virtual Key creation request (api-contract §4). A key is fixedly
 * bound to one user, one provider product (via the credential grant), one
 * purpose, and one or MORE projects (ADR-0018: {@code projectIds}, first entry
 * = primary).
 *
 * @param projectId
 *            the primary project (required — kept from the single-project
 *            contract); its grant is the explicitly chosen
 *            {@code credentialGrantId}
 * @param projectIds
 *            optional full list of projects the key may serve; when present it
 *            takes precedence and its first entry is the primary
 * @param allowedModels
 *            model IDs to authorize on the key; empty/absent grants all models
 *            of the credential grant
 * @param cachePolicy
 *            {@code "DISABLED"} (default), {@code "ENABLED"} (ADR-0009 header
 *            opt-in caching), or {@code "POLICY_EXACT_WITH_TOOLS"} (ADR-0031 D1
 *            headerless tool-aware deterministic caching)
 * @param cacheInjectionPolicy
 *            {@code "OFF"} (default), {@code "BREAKPOINTS"} (ADR-0023 Anthropic
 *            5m), {@code "BREAKPOINTS_1H"} (ADR-0031 D4-b Anthropic 1h + string
 *            system block), {@code "OPENAI_CACHE_KEY"} (ADR-0031 D4-a OpenAI
 *            {@code prompt_cache_key}), or {@code "FULL_1H"} (both)
 */
public record CreateVirtualKeyRequest(@Size(max = 200) String name, @NotNull UUID projectId, List<UUID> projectIds,
        @NotNull UUID providerProductId, @NotNull UUID credentialGrantId, @NotNull VirtualKeyPurpose purpose,
        List<@Size(max = 128) String> allowedModels,
        @Pattern(regexp = "DISABLED|ENABLED|POLICY_EXACT_WITH_TOOLS") String cachePolicy, Instant expiresAt,
        @Pattern(regexp = "OFF|BREAKPOINTS|BREAKPOINTS_1H|OPENAI_CACHE_KEY|FULL_1H") String cacheInjectionPolicy) {

    /** The shape every caller had before cache-injection policy existed. */
    public CreateVirtualKeyRequest(String name, UUID projectId, List<UUID> projectIds, UUID providerProductId,
            UUID credentialGrantId, VirtualKeyPurpose purpose, List<String> allowedModels, String cachePolicy,
            Instant expiresAt) {
        this(name, projectId, projectIds, providerProductId, credentialGrantId, purpose, allowedModels, cachePolicy,
                expiresAt, null);
    }

    /** The shape every caller had before expiry existed: never expires. */
    public CreateVirtualKeyRequest(String name, UUID projectId, List<UUID> projectIds, UUID providerProductId,
            UUID credentialGrantId, VirtualKeyPurpose purpose, List<String> allowedModels, String cachePolicy) {
        this(name, projectId, projectIds, providerProductId, credentialGrantId, purpose, allowedModels, cachePolicy,
                null, null);
    }
}
