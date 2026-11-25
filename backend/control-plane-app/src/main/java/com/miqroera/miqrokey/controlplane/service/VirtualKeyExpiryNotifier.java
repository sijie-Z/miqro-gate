package com.miqroera.miqrokey.controlplane.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Fires {@code VIRTUAL_KEY_EXPIRING} events for virtual keys expiring within
 * the next seven days — the direct mirror of {@link ConsumerKeyExpiryNotifier}.
 *
 * <p>
 * Inert by default: no alert rule of that type exists unless an admin creates
 * one (opt-in, webhook delivery through the standard dispatcher with per-(key,
 * day) dedupe). Without this, an expiry is <b>silent</b>: the holder discovers
 * it only when the key stops authenticating.
 * </p>
 *
 * <p>
 * Dedupe is per day rather than once-ever, deliberately unlike LiteLLM: a
 * single notification that an operator misses would mean the key expires
 * unwarned, and a daily reminder over seven days is acceptable noise for a
 * 50-account deployment.
 * </p>
 */
@Service
public class VirtualKeyExpiryNotifier {

    private static final Logger LOG = LoggerFactory.getLogger(VirtualKeyExpiryNotifier.class);
    private static final String TYPE = "VIRTUAL_KEY_EXPIRING";
    private static final int LOOKAHEAD_DAYS = 7;

    private final NamedParameterJdbcTemplate jdbc;
    private final AlertEventDispatcher dispatcher;

    public VirtualKeyExpiryNotifier(NamedParameterJdbcTemplate jdbc, AlertEventDispatcher dispatcher) {
        this.jdbc = jdbc;
        this.dispatcher = dispatcher;
    }

    @Scheduled(fixedDelayString = "${miqrokey.alerts.virtual-key-expiry-interval-ms:21600000}")
    public void scheduledCheck() {
        try {
            checkNow();
        } catch (Exception e) {
            LOG.warn("Virtual key expiry check failed", e);
        }
    }

    /** One pass: every tenant with an enabled expiring rule is scanned. */
    public void checkNow() {
        List<UUID> tenants = jdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM alert_rules WHERE type = :type AND enabled = TRUE",
                new MapSqlParameterSource("type", TYPE), UUID.class);
        Instant now = Instant.now();
        Instant horizon = now.plus(LOOKAHEAD_DAYS, ChronoUnit.DAYS);
        for (UUID tenantId : tenants) {
            // Only keys that can still be used: an already-revoked key expiring is
            // not news, and a key already past its expiry has already failed closed.
            List<ExpiringKey> expiring = jdbc.query("""
                    SELECT id, name, expires_at FROM virtual_keys
                    WHERE tenant_id = :tenantId
                      AND status IN ('ACTIVE', 'ROTATING')
                      AND expires_at >= :from AND expires_at <= :to
                    ORDER BY expires_at
                    """,
                    new MapSqlParameterSource("tenantId", tenantId).addValue("from", java.sql.Timestamp.from(now))
                            .addValue("to", java.sql.Timestamp.from(horizon)),
                    (rs, n) -> new ExpiringKey((UUID) rs.getObject("id"), rs.getString("name"),
                            rs.getTimestamp("expires_at").toInstant()));
            for (ExpiringKey key : expiring) {
                dispatcher.notifyVirtualKeyExpiring(tenantId, key.id().toString(), key.name(), key.expiresAt());
            }
        }
    }

    private record ExpiringKey(UUID id, String name, Instant expiresAt) {
    }
}
