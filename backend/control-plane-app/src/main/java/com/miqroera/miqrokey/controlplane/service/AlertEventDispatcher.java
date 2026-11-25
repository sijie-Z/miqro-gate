package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.service.WebhookEndpointService.WebhookEndpoint;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Shared alert-event delivery (G4.5 machinery extracted from
 * {@link AlertEvaluator}): signing, delivery attempts with exponential backoff,
 * and the due-retry sweep. Periodically evaluated rules (threshold metrics)
 * route through {@link #deliverEvent}; event-driven notification rule types
 * (model-approval transitions, F03) fire immediately through
 * {@link #notifyForType}, which looks up the tenant's enabled rules of that
 * type and records + delivers one event per rule.
 */
@Service
public class AlertEventDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(AlertEventDispatcher.class);

    static final int MAX_ATTEMPTS = 3;

    /**
     * Slack added to an endpoint's own timeout when leasing a retry, so the lease
     * always outlives the POST it guards. See {@link #claimRetry}.
     */
    private static final long CLAIM_SLACK_MS = 60_000L;

    private final NamedParameterJdbcTemplate jdbc;
    private final WebhookEndpointService endpointService;
    private final ObjectMapper objectMapper;

    public AlertEventDispatcher(NamedParameterJdbcTemplate jdbc, WebhookEndpointService endpointService,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.endpointService = endpointService;
        this.objectMapper = objectMapper;
    }

    /**
     * Records one FIRED event per enabled rule of the type (dedupe key
     * {@code type:eventDedupeKey} per rule) and delivers it when the rule has an
     * enabled endpoint. Used by the model-approval workflow: value is always 1 (the
     * occurrence itself), the notification detail lives in the event's
     * {@code payload_json} and is forwarded verbatim on every delivery attempt.
     */
    public void notifyForType(UUID tenantId, String type, Map<String, Object> details) {
        List<AlertRuleService.AlertRule> rules = enabledRulesOfType(tenantId, type);
        String dedupeKey = type + ":" + details.get("approvalId");
        for (AlertRuleService.AlertRule rule : rules) {
            fireEvent(rule, dedupeKey, details);
        }
    }

    /**
     * F60 batch 3 follow-up: one event per admin key expiring soon, deduplicated
     * per (key, day). Inert until an admin creates an
     * {@code ADMIN_API_KEY_EXPIRING} rule (default off).
     */
    public void notifyAdminKeyExpiring(UUID tenantId, String keyId, String name, Instant expiresAt) {
        List<AlertRuleService.AlertRule> rules = enabledRulesOfType(tenantId, "ADMIN_API_KEY_EXPIRING");
        if (rules.isEmpty()) {
            return;
        }
        String dedupeKey = "ADMIN_API_KEY_EXPIRING:" + keyId + ":" + java.time.LocalDate.now();
        Map<String, Object> details = Map.of("keyId", keyId, "name", name, "expiresAt", expiresAt.toString());
        for (AlertRuleService.AlertRule rule : rules) {
            fireEvent(rule, dedupeKey, details);
        }
    }

    /**
     * Issue #322: consumer-key expiring mirror of the admin-key notifier; same
     * per-(consumer, day) dedupe and opt-in rule semantics.
     */
    public void notifyConsumerKeyExpiring(UUID tenantId, String consumerId, String name, Instant expiresAt) {
        List<AlertRuleService.AlertRule> rules = enabledRulesOfType(tenantId, "CONSUMER_KEY_EXPIRING");
        if (rules.isEmpty()) {
            return;
        }
        String dedupeKey = "CONSUMER_KEY_EXPIRING:" + consumerId + ":" + java.time.LocalDate.now();
        Map<String, Object> details = Map.of("consumerId", consumerId, "name", name, "expiresAt", expiresAt.toString());
        for (AlertRuleService.AlertRule rule : rules) {
            fireEvent(rule, dedupeKey, details);
        }
    }

    /**
     * Virtual-key expiring, mirroring {@link #notifyConsumerKeyExpiring}: same
     * per-(key, day) dedupe, same opt-in rule semantics. Fires once a day while the
     * key is inside the look-ahead window rather than once ever — a single email an
     * operator misses would otherwise mean the key expires silently.
     */
    public void notifyVirtualKeyExpiring(UUID tenantId, String keyId, String name, java.time.Instant expiresAt) {
        List<AlertRuleService.AlertRule> rules = enabledRulesOfType(tenantId, "VIRTUAL_KEY_EXPIRING");
        if (rules.isEmpty()) {
            return;
        }
        String dedupeKey = "VIRTUAL_KEY_EXPIRING:" + keyId + ":" + java.time.LocalDate.now();
        Map<String, Object> details = Map.of("keyId", keyId, "name", name == null ? "" : name, "expiresAt",
                expiresAt.toString());
        for (AlertRuleService.AlertRule rule : rules) {
            fireEvent(rule, dedupeKey, details);
        }
    }

    /**
     * Inserts the event row and, when the rule carries an enabled endpoint,
     * delivers it.
     */
    private void fireEvent(AlertRuleService.AlertRule rule, String dedupeKey, Map<String, Object> details) {
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();
        Map<String, Object> stored = details;
        try {
            String payloadJson = objectMapper.writeValueAsString(stored);
            int inserted = jdbc.update(
                    """
                            INSERT INTO alert_events (id, tenant_id, rule_id, dedupe_key, occurred_at, value, status,
                                payload_json, created_at)
                            VALUES (:id, :tenantId, :ruleId, :dedupeKey, :occurredAt, 1, 'FIRED', :payloadJson::jsonb, :createdAt)
                            ON CONFLICT (tenant_id, rule_id, dedupe_key) DO NOTHING
                            """,
                    new MapSqlParameterSource("id", eventId).addValue("tenantId", rule.tenantId())
                            .addValue("ruleId", rule.id()).addValue("dedupeKey", dedupeKey)
                            .addValue("occurredAt", Timestamp.from(now)).addValue("payloadJson", payloadJson)
                            .addValue("createdAt", Timestamp.from(now)));
            if (inserted == 0) {
                return; // already fired for this approval transition
            }
        } catch (Exception e) {
            LOG.warn("Alert event recording failed for rule {}", rule.id(), e);
            return;
        }
        WebhookEndpoint endpoint = endpointOf(rule);
        if (endpoint == null) {
            LOG.info("Alert rule {} fired — no webhook endpoint configured", rule.name());
            return;
        }
        deliver(eventId, rule, endpoint, BigDecimal.ONE, now, details);
    }

    /**
     * Event already inserted by the evaluator: deliver it to the rule's endpoint.
     */
    public void deliverEvent(UUID tenantId, UUID eventId, AlertRuleService.AlertRule rule, BigDecimal value,
            Instant occurredAt) {
        deliverEvent(tenantId, eventId, rule, value, occurredAt, Map.of());
    }

    /**
     * Same, with attribution: the details are merged into the webhook envelope
     * (they must already be stored on the event's {@code payload_json} by the
     * caller — {@code retryDue()} rebuilds the body from the stored payload, so
     * details passed here but not stored would vanish on the first retry).
     */
    public void deliverEvent(UUID tenantId, UUID eventId, AlertRuleService.AlertRule rule, BigDecimal value,
            Instant occurredAt, Map<String, Object> details) {
        WebhookEndpoint endpoint = endpointOf(rule);
        if (endpoint == null) {
            LOG.info("Alert rule {} fired (value {}) — no webhook endpoint configured", rule.name(), value);
            return;
        }
        deliver(eventId, rule, endpoint, value, occurredAt, details);
    }

    private WebhookEndpoint endpointOf(AlertRuleService.AlertRule rule) {
        if (rule.webhookEndpointId() == null) {
            return null;
        }
        WebhookEndpoint endpoint = endpointService.get(rule.tenantId(), rule.webhookEndpointId());
        return endpoint.enabled() ? endpoint : null;
    }

    private void deliver(UUID eventId, AlertRuleService.AlertRule rule, WebhookEndpoint endpoint, BigDecimal value,
            Instant occurredAt, Map<String, Object> details) {
        // Delivery is a blocking HTTP POST to a tenant-controlled URL. When this runs
        // inside a caller's transaction (e.g. a model-approval review), holding the
        // connection and the row locks across that POST lets one slow endpoint stall
        // every review and, at enough concurrency, exhaust the pool. Defer to
        // after-commit so the write is durable and the transaction is closed first;
        // no transaction (the evaluator path) delivers immediately, as before.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deliverNow(eventId, rule, endpoint, value, occurredAt, details);
                }
            });
            return;
        }
        deliverNow(eventId, rule, endpoint, value, occurredAt, details);
    }

    private void deliverNow(UUID eventId, AlertRuleService.AlertRule rule, WebhookEndpoint endpoint, BigDecimal value,
            Instant occurredAt, Map<String, Object> details) {
        byte[] payload;
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("eventId", eventId.toString());
            envelope.put("ruleId", rule.id().toString());
            envelope.put("type", rule.type());
            envelope.put("value", value);
            envelope.put("occurredAt", occurredAt.toString());
            envelope.putAll(details);
            payload = objectMapper.writeValueAsBytes(envelope);
        } catch (Exception e) {
            LOG.warn("Alert payload serialization failed", e);
            return;
        }
        attempt(eventId, rule, endpoint, payload, 1);
    }

    private void attempt(UUID eventId, AlertRuleService.AlertRule rule, WebhookEndpoint endpoint, byte[] payload,
            int attempt) {
        Instant now = Instant.now();
        try {
            int status = endpointService.postSigned(endpoint, payload);
            if (status >= 200 && status < 300) {
                recordAttempt(eventId, endpoint, attempt, status, null, null);
                LOG.info("Alert {} delivered to endpoint {} (HTTP {})", eventId, endpoint.id(), status);
                return;
            }
            // Any non-2xx answer means the receiver did not accept the alert, so it is
            // a failed delivery — the operator-visible "响应码" of operations-runbook
            // §8 — not a delivered one. Only transient server errors are armed for the
            // exponential-backoff retry, mirroring the F12 SERVER_5XX retry vocabulary
            // (docs/database-schema.md); a rejected request (4xx) cannot succeed on a
            // retry, so it is recorded and left alone.
            boolean transientFailure = status >= 500 && status < 600;
            recordAttempt(eventId, endpoint, attempt, status, transientFailure ? nextRetryAt(attempt, now) : null,
                    "HTTP " + status);
            LOG.warn("Alert {} delivery attempt {} rejected by endpoint {} (HTTP {})", eventId, attempt, endpoint.id(),
                    status);
        } catch (Exception e) {
            LOG.warn("Alert {} delivery attempt {} failed", eventId, attempt);
            recordAttempt(eventId, endpoint, attempt, null, nextRetryAt(attempt, now), truncate(e.getMessage()));
        }
    }

    /**
     * Backoff deadline for a failed attempt: 2^attempt × 60s, or none once
     * exhausted.
     */
    private static Instant nextRetryAt(int attempt, Instant now) {
        return attempt < MAX_ATTEMPTS ? now.plusSeconds((long) Math.pow(2, attempt) * 60) : null;
    }

    /**
     * Retries deliveries whose backoff deadline passed. Only the newest attempt row
     * of a delivery is eligible: an attempt row keeps the {@code next_retry_at} it
     * was written with, so without this guard every sweep re-selects the same stale
     * rows and the {@link #MAX_ATTEMPTS} bound is never reached.
     *
     * <p>
     * Both switches gate a retry exactly as they gate the first delivery
     * ({@link #endpointOf}): disabling an endpoint or a rule stops this receiver
     * immediately, including retries that were already armed when it was disabled.
     * A suppressed retry keeps its backoff deadline, so re-enabling the switch
     * makes it eligible again on the next sweep.
     * </p>
     *
     * <p>
     * Deliveries are claimed before they are sent ({@link #claimRetry}): the SELECT
     * below is a plain read, so every control-plane instance running this sweep is
     * handed the same due rows and each would otherwise call the receiver for the
     * same attempt.
     * </p>
     */
    public void retryDue() {
        List<Map<String, Object>> due = jdbc.query("""
                SELECT a.event_id, a.endpoint_id, a.attempt, r.id AS rule_id, r.tenant_id
                FROM webhook_delivery_attempts a
                JOIN alert_events e ON e.id = a.event_id
                JOIN alert_rules r ON r.id = e.rule_id
                JOIN webhook_endpoints w ON w.id = a.endpoint_id
                WHERE a.next_retry_at IS NOT NULL AND a.next_retry_at <= now()
                  AND a.attempt < :maxAttempts
                  AND r.enabled = TRUE
                  AND w.enabled = TRUE
                  AND a.attempt = (SELECT max(b.attempt) FROM webhook_delivery_attempts b
                                   WHERE b.event_id = a.event_id AND b.endpoint_id = a.endpoint_id)
                """, new MapSqlParameterSource("maxAttempts", MAX_ATTEMPTS),
                (rs, rowNum) -> Map.of("eventId", rs.getObject("event_id"), "endpointId", rs.getObject("endpoint_id"),
                        "attempt", rs.getInt("attempt"), "ruleId", rs.getObject("rule_id"), "tenantId",
                        rs.getObject("tenant_id")));
        for (Map<String, Object> row : due) {
            UUID eventId = (UUID) row.get("eventId");
            UUID endpointId = (UUID) row.get("endpointId");
            int dueAttempt = (int) row.get("attempt");
            int attempt = dueAttempt + 1;
            UUID ruleId = (UUID) row.get("ruleId");
            UUID tenantId = (UUID) row.get("tenantId");
            try {
                WebhookEndpoint endpoint = endpointService.get(tenantId, endpointId);
                AlertEvent event = event(eventId);
                AlertRuleService.AlertRule rule = ruleFor(ruleId);
                // Second gate next to the SQL predicate: a switch flipped between the
                // sweep's SELECT and this iteration must still stop the delivery.
                if (event == null || rule == null || !rule.enabled() || !endpoint.enabled()) {
                    continue;
                }
                Map<String, Object> details = new LinkedHashMap<>();
                if (event.payloadJson() != null) {
                    try {
                        details.putAll(objectMapper.readValue(event.payloadJson(),
                                objectMapper.getTypeFactory().constructMapType(Map.class, String.class, Object.class)));
                    } catch (Exception ignored) {
                        // non-object payload_json — envelope only
                    }
                }
                Map<String, Object> envelope = new LinkedHashMap<>();
                envelope.put("eventId", eventId.toString());
                envelope.put("ruleId", ruleId.toString());
                envelope.put("type", rule.type());
                envelope.put("value", event.value());
                envelope.put("occurredAt", event.occurredAt().toString());
                envelope.putAll(details);
                byte[] payload = objectMapper.writeValueAsBytes(envelope);
                // Claim immediately before sending, never earlier: a claimed row whose
                // delivery never starts would stall until the lease expires.
                if (!claimRetry(eventId, endpointId, dueAttempt, (endpoint.timeoutMs() + CLAIM_SLACK_MS) / 1000.0)) {
                    LOG.debug("Alert {} attempt {} is already claimed by another instance", eventId, attempt);
                    continue;
                }
                attempt(eventId, rule, endpoint, payload, attempt);
            } catch (Exception e) {
                LOG.warn("Alert retry for event {} failed", eventId);
            }
        }
    }

    /**
     * Claims the right to send the retry that follows {@code dueAttempt}, by
     * pushing that attempt row's backoff deadline out by a lease. The deadline is
     * re-checked inside the {@code WHERE} clause, so PostgreSQL — not the two
     * sweeps' SELECTs — decides the winner: exactly one caller sees one row
     * updated, every other caller sees none and must not send.
     *
     * <p>
     * Both the eligibility check and the new deadline are computed on the database
     * clock, because the instances racing here are separate JVMs whose wall clocks
     * may disagree; the shared database is the only clock they can both be right
     * about.
     * </p>
     *
     * <p>
     * The lease has to outlive the POST it guards, or a receiver that is slow but
     * alive would be re-claimed and called twice — the duplication this exists to
     * prevent. It is therefore the endpoint's own timeout plus
     * {@link #CLAIM_SLACK_MS}, never a constant that a large {@code timeoutMs}
     * could outlast. Should the claimer die mid-POST, the lease simply expires and
     * the next sweep picks the row up again <em>at the same attempt number</em>: a
     * crash costs one backoff period of delay, not one of the {@link #MAX_ATTEMPTS}
     * attempts.
     * </p>
     *
     * @return {@code true} when this caller owns the retry and must send it
     */
    private boolean claimRetry(UUID eventId, UUID endpointId, int dueAttempt, double leaseSeconds) {
        int claimed = jdbc.update("""
                UPDATE webhook_delivery_attempts
                SET next_retry_at = now() + make_interval(secs => :leaseSeconds)
                WHERE event_id = :eventId AND endpoint_id = :endpointId AND attempt = :dueAttempt
                  AND next_retry_at IS NOT NULL AND next_retry_at <= now()
                """, new MapSqlParameterSource("leaseSeconds", leaseSeconds).addValue("eventId", eventId)
                .addValue("endpointId", endpointId).addValue("dueAttempt", dueAttempt));
        return claimed == 1;
    }

    private List<AlertRuleService.AlertRule> enabledRulesOfType(UUID tenantId, String type) {
        return jdbc.query("SELECT * FROM alert_rules WHERE tenant_id = :tenantId AND type = :type AND enabled = TRUE",
                new MapSqlParameterSource("tenantId", tenantId).addValue("type", type),
                (rs, rowNum) -> new AlertRuleService.AlertRule((UUID) rs.getObject("id"),
                        (UUID) rs.getObject("tenant_id"), rs.getString("name"), rs.getString("type"),
                        rs.getString("scope_json"), rs.getObject("threshold", BigDecimal.class),
                        rs.getInt("dedupe_minutes"), rs.getBoolean("enabled"),
                        (UUID) rs.getObject("webhook_endpoint_id"), rs.getLong("version"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at").toInstant() : null));
    }

    private void recordAttempt(UUID eventId, WebhookEndpoint endpoint, int attempt, Integer httpStatus,
            Instant nextRetryAt, String error) {
        jdbc.update("""
                INSERT INTO webhook_delivery_attempts
                    (id, tenant_id, event_id, endpoint_id, attempt, http_status, next_retry_at, error_message,
                     created_at)
                VALUES (:id, :tenantId, :eventId, :endpointId, :attempt, :httpStatus, :nextRetryAt, :error, now())
                ON CONFLICT (event_id, endpoint_id, attempt) DO UPDATE
                    SET http_status = EXCLUDED.http_status, next_retry_at = EXCLUDED.next_retry_at,
                        error_message = EXCLUDED.error_message
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", endpoint.tenantId())
                        .addValue("eventId", eventId).addValue("endpointId", endpoint.id()).addValue("attempt", attempt)
                        .addValue("httpStatus", httpStatus)
                        .addValue("nextRetryAt", nextRetryAt != null ? Timestamp.from(nextRetryAt) : null)
                        .addValue("error", error));
    }

    private AlertRuleService.AlertRule ruleFor(UUID ruleId) {
        List<AlertRuleService.AlertRule> found = jdbc.query("SELECT * FROM alert_rules WHERE id = :id",
                new MapSqlParameterSource("id", ruleId),
                (rs, rowNum) -> new AlertRuleService.AlertRule((UUID) rs.getObject("id"),
                        (UUID) rs.getObject("tenant_id"), rs.getString("name"), rs.getString("type"),
                        rs.getString("scope_json"), rs.getObject("threshold", BigDecimal.class),
                        rs.getInt("dedupe_minutes"), rs.getBoolean("enabled"),
                        (UUID) rs.getObject("webhook_endpoint_id"), rs.getLong("version"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at").toInstant() : null));
        return found.isEmpty() ? null : found.get(0);
    }

    private AlertEvent event(UUID eventId) {
        List<AlertEvent> found = jdbc.query("SELECT * FROM alert_events WHERE id = :id",
                new MapSqlParameterSource("id", eventId), EVENT_ROW_MAPPER);
        return found.isEmpty() ? null : found.get(0);
    }

    private static String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }

    private static final RowMapper<AlertEvent> EVENT_ROW_MAPPER = (rs, rowNum) -> new AlertEvent(
            (UUID) rs.getObject("id"), (UUID) rs.getObject("tenant_id"), (UUID) rs.getObject("rule_id"),
            rs.getString("dedupe_key"), rs.getTimestamp("occurred_at").toInstant(),
            rs.getObject("value", BigDecimal.class), rs.getString("status"), rs.getString("payload_json"),
            rs.getTimestamp("created_at").toInstant());

    public record AlertEvent(UUID id, UUID tenantId, UUID ruleId, String dedupeKey, Instant occurredAt,
            BigDecimal value, String status, String payloadJson, Instant createdAt) {
    }
}
