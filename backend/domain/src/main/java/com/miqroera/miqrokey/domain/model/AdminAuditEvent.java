package com.miqroera.miqrokey.domain.model;

import java.time.Instant;
import java.util.UUID;

/**
 * An append-only audit event recording admin actions. No foreign keys to
 * mutable tables — must survive deletions and schema migrations.
 *
 * <p>
 * {@code result} records the outcome of the attempt: {@code "SUCCESS"},
 * {@code "FAILURE"}, or {@code null} for rows written before the column existed
 * (unknown, not "succeeded"). A chain that only records successes cannot
 * distinguish "nobody tried" from "somebody tried and was refused", and for
 * credential governance the refused rotation / revocation / quota change is
 * exactly the signal worth keeping.
 * </p>
 *
 * <p>
 * ⚠️ {@code result} is deliberately <b>not</b> part of the hash input. The
 * chain covers <em>who did what, when</em>; adding the outcome would invalidate
 * verification of every pre-existing row. This is a recorded trade-off, not an
 * oversight: the outcome is tamper-visible but not tamper-evident.
 * </p>
 */
public record AdminAuditEvent(UUID id, UUID tenantId, UUID actorId, String action, String targetType, UUID targetId,
        String changeSummary, String gatewayRequestId, String adminRequestId, byte[] previousEventHash,
        byte[] currentEventHash, Instant createdAt, long chainPosition, String result) {

    /**
     * Outcome values the column accepts; null means "written before it existed".
     */
    public static final String RESULT_SUCCESS = "SUCCESS";
    public static final String RESULT_FAILURE = "FAILURE";

    /** The shape every caller had before the outcome column existed. */
    public AdminAuditEvent(UUID id, UUID tenantId, UUID actorId, String action, String targetType, UUID targetId,
            String changeSummary, String gatewayRequestId, String adminRequestId, byte[] previousEventHash,
            byte[] currentEventHash, Instant createdAt, long chainPosition) {
        this(id, tenantId, actorId, action, targetType, targetId, changeSummary, gatewayRequestId, adminRequestId,
                previousEventHash, currentEventHash, createdAt, chainPosition, null);
    }

    public AdminAuditEvent {
        if (previousEventHash != null) {
            previousEventHash = previousEventHash.clone();
        }
        currentEventHash = currentEventHash.clone();
    }

    @Override
    public byte[] previousEventHash() {
        return previousEventHash != null ? previousEventHash.clone() : null;
    }

    @Override
    public byte[] currentEventHash() {
        return currentEventHash.clone();
    }
}
