package com.miqroera.miqrokey.domain.repository;

import com.miqroera.miqrokey.domain.model.VirtualKey;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Repository for {@link VirtualKey} entities.
 */
public interface VirtualKeyRepository {

    Optional<VirtualKey> findById(UUID id);

    /**
     * Batch form of {@link #findById}: one query for the whole ID set. Used by list
     * rendering so the query count stays constant as rows grow.
     */
    List<VirtualKey> findAllByIds(Collection<UUID> ids);

    Optional<VirtualKey> findByPublicKeyId(String publicKeyId);

    List<VirtualKey> findAllByUserId(UUID userId);

    List<VirtualKey> findAllByTenantIdAndUserId(UUID tenantId, UUID userId);

    List<VirtualKey> findAllByProjectId(UUID projectId);

    List<VirtualKey> findAllByGrantId(UUID grantId);

    List<VirtualKey> findAllByTenantId(UUID tenantId);

    VirtualKey insert(VirtualKey virtualKey);

    /**
     * Narrow update of the lifecycle / metadata columns: name, status,
     * {@code revokedAt}, {@code replacedByKeyId} and the per-key request-side
     * cache-injection policy (ADR-0023), with an optimistic version bump.
     *
     * <p>
     * #1152 (owner ruling of 2026-09-22): the name carries the semantics. There is
     * no whole-row {@code replace} for this entity because no caller wants one —
     * the five operations are rotate / revoke / disable / enable / rename, and
     * every one of them changes only the columns above. {@code lastUsedAt} is
     * deliberately never written from the entity: reads expose it as
     * {@code COALESCE(virtual_keys.last_used_at, MAX(usage_event.occurred_at))}, so
     * the column is an override on top of a derived value — replaying a read value
     * into it would freeze the derived maximum at the moment of an unrelated save
     * (and revert a real override).
     * </p>
     */
    VirtualKey updateLifecycle(VirtualKey virtualKey);

    boolean existsByPublicKeyId(String publicKeyId);

    /**
     * Inserts the model authorization snapshot rows for a key
     * ({@code virtual_key_models}). The set is replaced atomically: existing rows
     * for the key are deleted first, then the given models are inserted. The
     * gateway snapshot picks the rows up within one refresh interval.
     */
    void replaceKeyModels(UUID tenantId, UUID virtualKeyId, Collection<String> modelIds);

    /**
     * Returns the model IDs authorized for a key (the intersection of the
     * creation-time snapshot and the grant is enforced by the gateway snapshot).
     */
    Set<String> findModelIds(UUID virtualKeyId);
}
