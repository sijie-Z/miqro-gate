package com.miqroera.miqrokey.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link CacheInvalidationListener} (ADR-0031 D7a).
 */
@DisplayName("CacheInvalidationListener")
class CacheInvalidationListenerTest {

    private static final String CHANNEL = "miqrokey_cache_invalidate";

    @Test
    @Timeout(30)
    @DisplayName("valid tenant:project payload triggers L1 project invalidation and skips malformed payloads")
    void notificationTriggersInvalidationAndIgnoresMalformed() throws Exception {
        UUID tenant = UUID.randomUUID();
        UUID project = UUID.randomUUID();
        Harness h = new Harness();
        CacheInvalidationListener listener = new CacheInvalidationListener(CHANNEL, () -> h.connection, h::record);
        try {
            h.awaitListen();
            h.enqueueNotification(new FakeNotification("other_channel", tenant + ":" + project));
            h.enqueueNotification(new FakeNotification(CHANNEL, "not-a-uuid:" + project));
            h.enqueueNotification(new FakeNotification(CHANNEL, tenant.toString()));
            h.enqueueNotification(new FakeNotification(CHANNEL, tenant + ":" + project + ":extra"));
            h.enqueueNotification(new FakeNotification(CHANNEL, tenant + ":" + project));
            assertThat(h.awaitInvalidation()).isTrue();
            assertThat(h.invalidated).containsExactly(new CacheInvalidationListener.Scope(tenant, project));
        } finally {
            listener.close();
        }
    }

    @Test
    @Timeout(30)
    @DisplayName("close stops daemon thread and releases dedicated JDBC connection")
    void closeStopsListener() throws Exception {
        Harness h = new Harness();
        CacheInvalidationListener listener = new CacheInvalidationListener(CHANNEL, () -> h.connection, h::record);
        try {
            h.awaitListen();
        } finally {
            listener.close();
        }
        verify(h.connection, timeout(5_000)).close();
        verify(h.statement, timeout(5_000)).close();
        assertThat(listener.listenerThread.isAlive()).isFalse();
    }

    @Test
    @Timeout(30)
    @DisplayName("reconnects with backoff after connection failure")
    void reconnectsAfterFailure() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        Harness h = new Harness();
        CacheInvalidationListener listener = new CacheInvalidationListener(CHANNEL, () -> {
            if (attempts.getAndIncrement() == 0) {
                throw new SQLException("simulated disconnect");
            }
            return h.connection;
        }, h::record);
        try {
            h.awaitListen();
            assertThat(attempts.get()).isGreaterThanOrEqualTo(2);
        } finally {
            listener.close();
        }
    }

    private static final class Harness {
        final Connection connection = mock(Connection.class);
        final Statement statement = mock(Statement.class);
        final PGConnection pg = mock(PGConnection.class);
        final LinkedBlockingQueue<PGNotification> notifications = new LinkedBlockingQueue<>();
        final CopyOnWriteArrayList<CacheInvalidationListener.Scope> invalidated = new CopyOnWriteArrayList<>();
        private final CountDownLatch listened = new CountDownLatch(1);
        private final CountDownLatch invalidatedLatch = new CountDownLatch(1);

        Harness() throws SQLException {
            when(connection.createStatement()).thenReturn(statement);
            doAnswer(invocation -> {
                listened.countDown();
                return true;
            }).when(statement).execute(anyString());
            when(connection.unwrap(eq(PGConnection.class))).thenReturn(pg);
            doAnswer(invocation -> {
                int timeoutMillis = invocation.getArgument(0);
                PGNotification notification = notifications.poll(timeoutMillis, TimeUnit.MILLISECONDS);
                return notification == null ? null : new PGNotification[]{notification};
            }).when(pg).getNotifications(anyInt());
        }

        void record(UUID tenantId, UUID projectId) {
            invalidated.add(new CacheInvalidationListener.Scope(tenantId, projectId));
            invalidatedLatch.countDown();
        }

        void enqueueNotification(PGNotification notification) {
            notifications.offer(notification);
        }

        void awaitListen() throws InterruptedException {
            assertThat(listened.await(5, TimeUnit.SECONDS)).as("LISTEN must be issued").isTrue();
        }

        boolean awaitInvalidation() throws InterruptedException {
            return invalidatedLatch.await(5, TimeUnit.SECONDS);
        }
    }

    private record FakeNotification(String name, String parameter) implements PGNotification {
        @Override
        public String getName() {
            return name;
        }

        @Override
        public int getPID() {
            return 0;
        }

        @Override
        public String getParameter() {
            return parameter;
        }
    }
}
