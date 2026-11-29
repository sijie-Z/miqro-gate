package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.support.RouteSnapshotRefreshNotifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link RouteRefreshPublisher} backed by {@link RouteSnapshotRefreshNotifier}
 * (PostgreSQL {@code pg_notify}). The notification is sent AFTER the enclosing
 * transaction commits, so the gateway never refreshes against uncommitted rows.
 */
@Component
public class RouteRefreshPublisherAfterCommit implements RouteRefreshPublisher {

    private final ObjectProvider<RouteSnapshotRefreshNotifier> notifier;

    public RouteRefreshPublisherAfterCommit(ObjectProvider<RouteSnapshotRefreshNotifier> notifier) {
        this.notifier = notifier;
    }

    @Override
    public void publishChanged() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            // No transaction to wait for: the caller's writes are already committed
            // (auto-commit) or there were none, so the gateway can be told now.
            // Returning silently here used to turn "publish" into a no-op for any
            // caller that is not @Transactional — the write landed and no refresh
            // was ever sent, leaving the gateway on its previous snapshot until the
            // next periodic reload.
            notifyNow();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                notifyNow();
            }
        });
    }

    /**
     * Never throws: a refresh signal must not fail the transaction that sent it.
     */
    private void notifyNow() {
        RouteSnapshotRefreshNotifier n = notifier.getIfAvailable();
        if (n != null) {
            n.notifyChanged();
        }
    }
}
