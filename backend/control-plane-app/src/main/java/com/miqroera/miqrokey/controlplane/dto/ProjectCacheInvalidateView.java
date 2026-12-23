package com.miqroera.miqrokey.controlplane.dto;

import java.util.UUID;

/**
 * Response of an audited project cache invalidation (ADR-0031 D7a).
 *
 * @param projectId
 *            target project whose L2 rows were expired and L1 broadcast was
 *            sent
 * @param expiredEntries
 *            number of active L2 {@code cache_entry} rows marked expired
 */
public record ProjectCacheInvalidateView(UUID projectId, int expiredEntries) {
}
