package com.miqroera.miqrokey.controlplane.dto;

import com.miqroera.miqrokey.domain.model.VirtualKeyPurpose;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One ACTIVE Virtual Key that hits at least one risk in the admin risk
 * inventory: it never expires, it has not been used within the stale window, or
 * it expires within {@code EXPIRING_SOON} days.
 *
 * <p>
 * Metadata only, exactly like {@link VirtualKeyView}: no secret, digest, prefix
 * or any other key material is part of this view. {@code risks} carries the
 * stable codes {@code NEVER_EXPIRES}, {@code STALE} and {@code EXPIRING_SOON},
 * in that order when more than one applies.
 * </p>
 */
public record KeyRisk(UUID id, String name, UUID userId, String username, UUID projectId, String projectName,
        VirtualKeyPurpose purpose, Instant createdAt, Instant lastUsedAt, Instant expiresAt, List<String> risks) {
}
