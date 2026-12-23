package com.miqroera.miqrokey.gateway.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Cross-replica L1 cache invalidation listener (ADR-0031 D7a): subscribes to
 * the control plane's PostgreSQL {@code pg_notify} channel and evicts L1 cache
 * entries for the notified {@code <tenantId>:<projectId>} pair across all
 * gateway replicas without deleting persistent L2 rows.
 *
 * <p>
 * Runs on a dedicated {@code DriverManager} connection (never the Hikari pool —
 * {@code LISTEN} pins the connection for the process lifetime) in a daemon
 * thread; never touches the Reactor event loop.
 * </p>
 */
public final class CacheInvalidationListener implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CacheInvalidationListener.class);

    private static final Pattern SAFE_CHANNEL = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final int POLL_TIMEOUT_MS = 2000;
    private static final long INITIAL_BACKOFF_MS = 500;
    private static final long MAX_BACKOFF_MS = 30_000;

    /** Creates the dedicated LISTEN connection; production uses DriverManager. */
    public interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    /** Parsed {@code tenantId:projectId} invalidation scope. */
    public record Scope(UUID tenantId, UUID projectId) {
    }

    private final String channel;
    private final ConnectionFactory connectionFactory;
    private final BiConsumer<UUID, UUID> projectInvalidator;
    private final AtomicBoolean running = new AtomicBoolean(true);
    final Thread listenerThread;

    public CacheInvalidationListener(String channel, ConnectionFactory connectionFactory,
            BiConsumer<UUID, UUID> projectInvalidator) {
        this.channel = Objects.requireNonNull(channel, "channel");
        if (!SAFE_CHANNEL.matcher(this.channel).matches()) {
            throw new IllegalArgumentException("Invalid PostgreSQL LISTEN channel: " + this.channel);
        }
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory");
        this.projectInvalidator = Objects.requireNonNull(projectInvalidator, "projectInvalidator");
        this.listenerThread = new Thread(this::run, "cache-invalidate-notify-listener");
        this.listenerThread.setDaemon(true);
        this.listenerThread.start();
    }

    static Scope parsePayload(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        int sep = payload.indexOf(':');
        if (sep <= 0 || payload.indexOf(':', sep + 1) >= 0) {
            return null;
        }
        try {
            UUID tenantId = UUID.fromString(payload.substring(0, sep).trim());
            UUID projectId = UUID.fromString(payload.substring(sep + 1).trim());
            return new Scope(tenantId, projectId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void run() {
        long backoff = INITIAL_BACKOFF_MS;
        while (running.get()) {
            try (Connection connection = connectionFactory.open()) {
                backoff = INITIAL_BACKOFF_MS;
                log.info("Cache invalidation listener connected on channel '{}'", channel);
                listenLoop(connection);
            } catch (Exception e) {
                if (!running.get()) {
                    break;
                }
                log.warn("Cache invalidation listener connection lost (retrying in {}ms): {}", backoff, e.getMessage());
                sleep(backoff);
                backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
            }
        }
        log.info("Cache invalidation listener stopped");
    }

    private void listenLoop(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("LISTEN " + channel);
        }
        while (running.get()) {
            org.postgresql.PGNotification[] notifications = connection.unwrap(org.postgresql.PGConnection.class)
                    .getNotifications(POLL_TIMEOUT_MS);
            if (notifications != null) {
                for (org.postgresql.PGNotification notification : notifications) {
                    if (!channel.equals(notification.getName())) {
                        continue;
                    }
                    Scope scope = parsePayload(notification.getParameter());
                    if (scope == null) {
                        log.debug("Ignoring malformed cache invalidation payload on channel '{}'", channel);
                        continue;
                    }
                    try {
                        log.debug("Evicting L1 cache for project {} in tenant {}", scope.projectId(), scope.tenantId());
                        projectInvalidator.accept(scope.tenantId(), scope.projectId());
                    } catch (Exception e) {
                        log.warn("Cache invalidation callback failed for project {}: {}", scope.projectId(),
                                e.getMessage());
                    }
                }
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (!running.getAndSet(false)) {
            return;
        }
        listenerThread.interrupt();
        try {
            listenerThread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
