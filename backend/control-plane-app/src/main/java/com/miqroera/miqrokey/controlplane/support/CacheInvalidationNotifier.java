package com.miqroera.miqrokey.controlplane.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Publishes PostgreSQL {@code pg_notify} on {@value #CHANNEL} after an audited
 * project cache invalidation commits on the control plane, so every gateway
 * replica evicts its in-memory L1 project entries (ADR-0031 D7a).
 *
 * <p>
 * Failures are logged and swallowed: L2 rows are already marked expired in
 * PostgreSQL and L1 entries age out within their short TTL.
 * </p>
 */
@Component
public class CacheInvalidationNotifier {

    /**
     * Contractual channel name shared with the gateway L1 invalidation listener.
     */
    public static final String CHANNEL = "miqrokey_cache_invalidate";

    private static final Logger log = LoggerFactory.getLogger(CacheInvalidationNotifier.class);

    private final NamedParameterJdbcTemplate jdbc;

    public CacheInvalidationNotifier(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Broadcasts {@code tenantId:projectId} invalidation; never throws. */
    public void notifyProjectInvalidated(UUID tenantId, UUID projectId) {
        if (tenantId == null || projectId == null) {
            return;
        }
        try {
            // Parameterized query via JdbcTemplate.query(... -> null): pg_notify returns
            // void,
            // and jdbc.update("SELECT pg_notify(...)") would raise
            // UnexpectedResultException on pgjdbc.
            String payload = tenantId + ":" + projectId;
            jdbc.getJdbcTemplate().query("SELECT pg_notify(?, ?)", ps -> {
                ps.setString(1, CHANNEL);
                ps.setString(2, payload);
            }, rs -> null);
            log.debug("Published cache invalidation notification on channel '{}' for project {}", CHANNEL, projectId);
        } catch (Exception e) {
            log.warn("Failed to publish cache invalidation notification on channel '{}': {}", CHANNEL, e.getMessage());
        }
    }
}
