package com.miqroera.miqrokey.controlplane.service;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Shared ADR-0029 D7 routability predicate for {@code VIRTUAL_KEY} quota
 * scopes. Both {@link QuotaEnforcementService} (skipping non-routable key rules
 * during enforcement evaluation) and {@link AdminQuotaRuleService} (marking
 * {@code scopeInactive} on admin/self-service rule views) call this single
 * definition so the gate and the console can never drift apart.
 *
 * <p>
 * A virtual key is currently routable iff all three hold — matching
 * {@code JdbcRouteSnapshotLoader.loadKeys} plus the request-time expiry check
 * in {@code VirtualKeyResolver}:
 * </p>
 * <ul>
 * <li>its owning user is {@code ACTIVE},</li>
 * <li>{@code expires_at} is {@code NULL} or strictly after {@code now},</li>
 * <li>its status is {@code ACTIVE}, or {@code ROTATING} inside its grace window
 * ({@code revoked_at > now}).</li>
 * </ul>
 */
final class VirtualKeyRoutability {

    private static final String ROUTABLE_WHERE = """
            u.status = 'ACTIVE'
              AND (vk.expires_at IS NULL OR vk.expires_at > :now)
              AND (vk.status = 'ACTIVE' OR (vk.status = 'ROTATING' AND vk.revoked_at > :now))
            """;

    private VirtualKeyRoutability() {
    }

    /** Every currently routable virtual key id across all tenants. */
    static Set<UUID> routableKeyIds(NamedParameterJdbcTemplate jdbc, Instant now) {
        List<UUID> ids = jdbc.query("""
                SELECT vk.id
                  FROM virtual_keys vk
                  JOIN users u ON u.id = vk.user_id AND u.tenant_id = vk.tenant_id
                 WHERE
                """ + ROUTABLE_WHERE, new MapSqlParameterSource("now", Timestamp.from(now)),
                (rs, rowNum) -> (UUID) rs.getObject("id"));
        return Set.copyOf(ids);
    }

    /**
     * Subset of {@code keyIds} in {@code tenantId} that are currently routable at
     * {@code now}. Returns an empty set without issuing SQL when {@code keyIds} is
     * empty.
     */
    static Set<UUID> routableKeyIds(NamedParameterJdbcTemplate jdbc, UUID tenantId, Set<UUID> keyIds, Instant now) {
        if (keyIds == null || keyIds.isEmpty()) {
            return Set.of();
        }
        List<UUID> ids = jdbc.query("""
                SELECT vk.id
                  FROM virtual_keys vk
                  JOIN users u ON u.id = vk.user_id AND u.tenant_id = vk.tenant_id
                 WHERE vk.tenant_id = :tenantId
                   AND vk.id IN (:keyIds)
                   AND
                """ + ROUTABLE_WHERE, new MapSqlParameterSource("tenantId", tenantId).addValue("keyIds", keyIds)
                .addValue("now", Timestamp.from(now)), (rs, rowNum) -> (UUID) rs.getObject("id"));
        return Set.copyOf(ids);
    }
}
