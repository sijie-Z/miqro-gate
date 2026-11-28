package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.dto.KeyRisk;
import com.miqroera.miqrokey.controlplane.dto.VirtualKeyRiskView;
import com.miqroera.miqrokey.domain.model.VirtualKeyPurpose;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Read-only admin Virtual Key risk inventory (cross-user, tenant-scoped): one
 * join over {@code virtual_keys}, {@code users} and {@code projects}, then the
 * three posture flags are derived in Java from a single clock reading.
 *
 * <p>
 * The flags are part of the API contract and their boundaries matter:
 * </p>
 * <ul>
 * <li>{@code NEVER_EXPIRES}: {@code expires_at IS NULL}.</li>
 * <li>{@code STALE}: {@code last_used_at IS NULL} or
 * {@code last_used_at < now - staleDays} — strictly before, so a key last used
 * exactly {@code staleDays} ago is not stale yet.</li>
 * <li>{@code EXPIRING_SOON}: {@code expires_at IS NOT NULL} and
 * {@code expires_at <= now + 7 days} — inclusive, so a key expiring exactly at
 * the boundary is flagged.</li>
 * </ul>
 *
 * <p>
 * Only {@code status = 'ACTIVE'} rows are counted or listed; DISABLED, REVOKED
 * and ROTATING keys are outside the inventory. The response never carries key
 * material (no digest, prefix, last four or plaintext).
 * </p>
 */
@Service
public class AdminVirtualKeyRiskService {

    /** A key expiring within this many days is flagged EXPIRING_SOON. */
    public static final int EXPIRING_SOON_DAYS = 7;
    /** Default STALE window when the caller does not pass {@code staleDays}. */
    public static final int DEFAULT_STALE_DAYS = 90;
    public static final int MIN_STALE_DAYS = 1;
    public static final int MAX_STALE_DAYS = 365;

    public static final String RISK_NEVER_EXPIRES = "NEVER_EXPIRES";
    public static final String RISK_STALE = "STALE";
    public static final String RISK_EXPIRING_SOON = "EXPIRING_SOON";

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public AdminVirtualKeyRiskService(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public VirtualKeyRiskView inventory(UUID tenantId, Integer requestedStaleDays) {
        int staleDays = resolveStaleDays(requestedStaleDays);
        Instant now = clock.instant();
        Instant staleCutoff = now.minus(Duration.ofDays(staleDays));
        Instant expiryCutoff = now.plus(Duration.ofDays(EXPIRING_SOON_DAYS));

        List<KeyRow> rows = jdbc.query("""
                SELECT vk.id, vk.name, vk.user_id, u.username, vk.project_id, p.name AS project_name,
                       vk.purpose, vk.created_at, vk.last_used_at, vk.expires_at
                FROM virtual_keys vk
                JOIN users u ON u.tenant_id = vk.tenant_id AND u.id = vk.user_id
                JOIN projects p ON p.tenant_id = vk.tenant_id AND p.id = vk.project_id
                WHERE vk.tenant_id = :tenantId
                  AND vk.status = 'ACTIVE'
                ORDER BY vk.created_at ASC, vk.id ASC
                """, new MapSqlParameterSource("tenantId", tenantId), ROW_MAPPER);

        long neverExpires = 0;
        long stale = 0;
        long expiringSoon = 0;
        List<KeyRisk> keys = new ArrayList<>();
        for (KeyRow row : rows) {
            boolean never = row.expiresAt() == null;
            // Strictly before: last use exactly staleDays ago is not stale yet.
            boolean isStale = row.lastUsedAt() == null || row.lastUsedAt().isBefore(staleCutoff);
            // Inclusive: expiresAt <= now + 7 days, so the boundary itself hits.
            boolean expiring = row.expiresAt() != null && !row.expiresAt().isAfter(expiryCutoff);

            if (never) {
                neverExpires++;
            }
            if (isStale) {
                stale++;
            }
            if (expiring) {
                expiringSoon++;
            }

            if (!never && !isStale && !expiring) {
                continue;
            }
            List<String> risks = new ArrayList<>(3);
            if (never) {
                risks.add(RISK_NEVER_EXPIRES);
            }
            if (isStale) {
                risks.add(RISK_STALE);
            }
            if (expiring) {
                risks.add(RISK_EXPIRING_SOON);
            }
            keys.add(new KeyRisk(row.id(), row.name(), row.userId(), row.username(), row.projectId(), row.projectName(),
                    row.purpose(), row.createdAt(), row.lastUsedAt(), row.expiresAt(), risks));
        }

        return new VirtualKeyRiskView(now, staleDays, rows.size(), neverExpires, stale, expiringSoon, keys);
    }

    private static int resolveStaleDays(Integer requested) {
        if (requested == null) {
            return DEFAULT_STALE_DAYS;
        }
        if (requested < MIN_STALE_DAYS || requested > MAX_STALE_DAYS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PARAM_INVALID",
                    "staleDays must be between " + MIN_STALE_DAYS + " and " + MAX_STALE_DAYS);
        }
        return requested;
    }

    private record KeyRow(UUID id, String name, UUID userId, String username, UUID projectId, String projectName,
            VirtualKeyPurpose purpose, Instant createdAt, Instant lastUsedAt, Instant expiresAt) {
    }

    private static final RowMapper<KeyRow> ROW_MAPPER = (rs, rowNum) -> new KeyRow(rs.getObject("id", UUID.class),
            rs.getString("name"), rs.getObject("user_id", UUID.class), rs.getString("username"),
            rs.getObject("project_id", UUID.class), rs.getString("project_name"),
            VirtualKeyPurpose.valueOf(rs.getString("purpose")), rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("last_used_at") != null ? rs.getTimestamp("last_used_at").toInstant() : null,
            rs.getTimestamp("expires_at") != null ? rs.getTimestamp("expires_at").toInstant() : null);
}
