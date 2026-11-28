package com.miqroera.miqrokey.controlplane.dto;

import java.time.Instant;
import java.util.List;

/**
 * Read-only admin inventory of Virtual Key posture. Counts cover every ACTIVE
 * key in the tenant ({@code totalActive} is the denominator); {@code keys}
 * lists only the rows that hit at least one risk, oldest first.
 *
 * <p>
 * All three flags are derived from one clock reading ({@code generatedAt}), so
 * a response can never straddle a boundary halfway through. The exact
 * semantics are part of the contract: {@code STALE} means
 * {@code lastUsedAt < generatedAt - staleDays} (strictly before; a key used
 * exactly {@code staleDays} ago is not stale yet), while
 * {@code EXPIRING_SOON} means {@code expiresAt <= generatedAt + 7 days}
 * (inclusive). {@code NEVER_EXPIRES} means {@code expiresAt} is null.
 * </p>
 */
public record VirtualKeyRiskView(Instant generatedAt, int staleDays, long totalActive, long neverExpires, long stale,
        long expiringSoon, List<KeyRisk> keys) {
}
