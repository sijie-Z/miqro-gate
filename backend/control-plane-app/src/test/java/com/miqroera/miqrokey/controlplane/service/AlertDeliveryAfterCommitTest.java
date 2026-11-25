package com.miqroera.miqrokey.controlplane.service;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Delivery must not run inside the caller's transaction.
 *
 * <p>
 * A model approval reviews inside {@code @Transactional}; the alert it raises
 * is delivered by a blocking HTTP POST to a tenant-controlled URL with a
 * timeout that can reach ten minutes. Holding the connection and row locks
 * across that POST lets one slow endpoint stall every review, and at enough
 * concurrent reviews it exhausts the pool for the whole control plane.
 * </p>
 */
@DisplayName("AlertEventDispatcher defers delivery to after-commit")
class AlertDeliveryAfterCommitTest {

    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final WebhookEndpointService endpointService = mock(WebhookEndpointService.class);
    private final AlertEventDispatcher dispatcher = new AlertEventDispatcher(jdbc, endpointService, new ObjectMapper());

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clear();
        }
    }

    private static AlertRuleService.AlertRule rule(UUID endpointId) {
        return new AlertRuleService.AlertRule(UUID.randomUUID(), UUID.randomUUID(), "rule", "MODEL_APPROVAL_APPROVED",
                null, BigDecimal.ONE, 60, true, endpointId, 0L, Instant.now(), Instant.now());
    }

    private static WebhookEndpointService.WebhookEndpoint endpoint() {
        return new WebhookEndpointService.WebhookEndpoint(UUID.randomUUID(), UUID.randomUUID(), "hook",
                "https://example.com/h", new byte[16], new byte[12], "v1", true, 5000, 0L, Instant.now(),
                Instant.now());
    }

    @Test
    @DisplayName("inside a transaction the POST waits for commit")
    void deliveryIsDeferredUntilAfterCommit() throws Exception {
        UUID endpointId = UUID.randomUUID();
        when(endpointService.get(any(), any())).thenReturn(endpoint());

        TransactionSynchronizationManager.initSynchronization();
        try {
            dispatcher.deliverEvent(UUID.randomUUID(), UUID.randomUUID(), rule(endpointId), BigDecimal.ONE,
                    Instant.now());

            // Nothing has been sent yet: the transaction is still open.
            verify(endpointService, never()).postSigned(any(), any());

            List<TransactionSynchronization> pending = new ArrayList<>(
                    TransactionSynchronizationManager.getSynchronizations());
            assertThat(pending).hasSize(1);

            // Commit fires the deferred callback, which delivers.
            pending.forEach(TransactionSynchronization::afterCommit);
            verify(endpointService).postSigned(any(), any());
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }

    @Test
    @DisplayName("outside a transaction delivery stays synchronous")
    void deliveryIsImmediateWithoutTransaction() throws Exception {
        UUID endpointId = UUID.randomUUID();
        when(endpointService.get(any(), any())).thenReturn(endpoint());
        when(endpointService.postSigned(any(), any())).thenReturn(200);

        dispatcher.deliverEvent(UUID.randomUUID(), UUID.randomUUID(), rule(endpointId), BigDecimal.ONE, Instant.now());

        // The evaluator path has no transaction and must keep delivering inline.
        verify(endpointService).postSigned(any(), any());
    }
}
