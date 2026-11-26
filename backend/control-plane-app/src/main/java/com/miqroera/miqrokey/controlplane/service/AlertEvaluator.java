package com.miqroera.miqrokey.controlplane.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Alert evaluation (G4.5, {@code alert_rules} V12): every enabled rule's metric
 * is computed over a rolling hour, compared to the threshold, deduplicated per
 * (rule, hour bucket / reset window), and delivered by
 * {@link AlertEventDispatcher} (signing, attempts, retries). Event-driven
 * notification rule types (model-approval transitions, F03) never reach this
 * evaluator's metric switch — the workflow fires them immediately through the
 * same dispatcher.
 *
 * <p>
 * Metrics (all over the last rolling hour, scoped to the rule's own tenant):
 * <ul>
 * <li>{@code USAGE_MISSING_RATE}: share of events with
 * {@code usage_missing}.</li>
 * <li>{@code UPSTREAM_ERROR_RATE}: share of non-2xx upstream status codes.</li>
 * <li>{@code BALANCE_UNAVAILABLE}: count of UNAVAILABLE quota snapshots synced
 * in the hour (threshold is the alerting count).</li>
 * <li>{@code USAGE_SURGE}: event count ratio current hour / previous hour.</li>
 * <li>{@code USAGE_QUEUE_SATURATION} (F07, #245): usage events the gateway LOST
 * to a saturated bounded queue in the hour — written by the gateway as
 * {@code gateway_queue_signal} fact rows under the platform tenant, never
 * queried from the gateway hot path.</li>
 * <li>{@code UPSTREAM_RATE_LIMITED} (ADR-0026 option D, #706): COUNT of
 * upstream 429 answers in the hour. A count on purpose — the share already
 * lives in {@code UPSTREAM_ERROR_RATE}, which mixes throttling with failure,
 * and the two call for different responses. The gateway's own quota 429s never
 * reach upstream and carry no upstream status, so they are not counted.</li>
 * <li>{@code KEY_REQUEST_RATE} (ADR-0026 option D, #706): the BUSIEST key's
 * request count in the hour — the tenant-wide {@code USAGE_SURGE} cannot say
 * who is surging. The fired event's {@code payload_json} carries that key's id
 * and name, because the signal is only actionable with attribution.</li>
 * </ul>
 * </p>
 */
@Service
public class AlertEvaluator {

    private static final Logger LOG = LoggerFactory.getLogger(AlertEvaluator.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final AlertEventDispatcher dispatcher;
    private final AdminBudgetService budgetService;
    private final AdminQuotaRuleService quotaRuleService;
    private final ObjectMapper objectMapper;

    public AlertEvaluator(NamedParameterJdbcTemplate jdbc, AlertEventDispatcher dispatcher,
            AdminBudgetService budgetService, AdminQuotaRuleService quotaRuleService, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.dispatcher = dispatcher;
        this.budgetService = budgetService;
        this.quotaRuleService = quotaRuleService;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${miqrokey.alerts.evaluation-interval-ms:300000}")
    public void evaluateAll() {
        try {
            List<AlertRuleService.AlertRule> rules = jdbc.query("SELECT * FROM alert_rules WHERE enabled = TRUE",
                    new MapSqlParameterSource(), RULE_ROW_MAPPER);
            for (AlertRuleService.AlertRule rule : rules) {
                // #1168: one sick rule must not abort the cycle — the remaining
                // rules are still evaluated, and the failure is logged with its
                // ruleId (the debugging anchor).
                try {
                    evaluate(rule);
                } catch (Exception e) {
                    LOG.warn("Alert rule evaluation failed (ruleId={}, type={}): {}", rule.id(), rule.type(),
                            e.getMessage(), e);
                }
            }
        } catch (Exception e) {
            // Only the rule query itself can still land here — nothing was
            // evaluated, but the due-retry sweep below must not be skipped.
            LOG.warn("Alert evaluation cycle failed", e);
        }
        // #1168: the due-retry sweep runs whatever happened in the evaluation
        // stage — a sick rule postponing every armed retry would widen its fault
        // to all alert delivery. Order unchanged (evaluate first, sweep after);
        // a sweep failure gets its own WARN instead of killing the cycle.
        try {
            dispatcher.retryDue();
        } catch (Exception e) {
            LOG.warn("Alert retry sweep failed", e);
        }
    }

    private void evaluate(AlertRuleService.AlertRule rule) {
        BigDecimal value = metric(rule.type(), rule.tenantId(), rule.scopeJson());
        if (value == null || value.compareTo(rule.threshold()) < 0) {
            return;
        }
        // Scoped watermarks dedupe per reset window, not per configured interval:
        // budgets are monthly and quota rules reset daily/weekly/monthly, so a
        // per-minute bucket would fire the same budget every few minutes. The other
        // metrics honour the rule's own `dedupeMinutes` — it is stored, validated and
        // documented, and for a long time the evaluator ignored it and always used a
        // one-hour bucket, so an operator who set 5 or 1440 silently got 60.
        String dedupeKey;
        switch (rule.type()) {
            case "BUDGET_THRESHOLD" -> dedupeKey = "BUDGET_THRESHOLD:" + YearMonth.now();
            case "QUOTA_THRESHOLD" ->
                dedupeKey = "QUOTA_THRESHOLD:" + quotaWindowEpoch(rule.tenantId(), rule.scopeJson());
            default -> dedupeKey = rule.type() + ":" + dedupeBucket(Instant.now(), rule.dedupeMinutes());
        }
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();
        // Attribution rides on the event's payload_json so a retry replays it:
        // AlertEventDispatcher.retryDue() rebuilds the webhook body from the
        // stored payload, not from a re-query.
        Map<String, Object> details = detailsFor(rule);
        String payloadJson = details.isEmpty() ? null : toJson(details);
        int inserted = jdbc.update("""
                INSERT INTO alert_events (id, tenant_id, rule_id, dedupe_key, occurred_at, value, status,
                    payload_json, created_at)
                VALUES (:id, :tenantId, :ruleId, :dedupeKey, :occurredAt, :value, 'FIRED',
                    :payloadJson::jsonb, :createdAt)
                ON CONFLICT (tenant_id, rule_id, dedupe_key) DO NOTHING
                """,
                new MapSqlParameterSource("id", eventId).addValue("tenantId", rule.tenantId())
                        .addValue("ruleId", rule.id()).addValue("dedupeKey", dedupeKey)
                        .addValue("occurredAt", Timestamp.from(now)).addValue("value", value)
                        .addValue("payloadJson", payloadJson).addValue("createdAt", Timestamp.from(now)));
        if (inserted == 0) {
            return; // deduplicated within the window — no new event, no delivery
        }
        dispatcher.deliverEvent(rule.tenantId(), eventId, rule, value, now, details);
    }

    /**
     * Attribution for the metrics that need it, computed only when a rule actually
     * fires. A metric whose signal is "somebody is doing this a lot" is not
     * actionable without naming the somebody.
     */
    private Map<String, Object> detailsFor(AlertRuleService.AlertRule rule) {
        if (!"KEY_REQUEST_RATE".equals(rule.type())) {
            return Map.of();
        }
        TopKey top = topKeyOfHour(rule.tenantId());
        if (top == null) {
            return Map.of();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        if (top.keyId() != null) {
            details.put("keyId", top.keyId().toString());
        }
        if (top.keyName() != null) {
            details.put("keyName", top.keyName());
        }
        details.put("requests", top.requests());
        return details;
    }

    private String toJson(Map<String, Object> details) {
        try {
            return objectMapper.writeValueAsString(details);
        } catch (Exception e) {
            LOG.warn("Alert attribution serialization failed", e);
            return null;
        }
    }

    /**
     * Metric over the last rolling hour; ratio in 0..1, surge as a ratio.
     *
     * <p>
     * Every metric is scoped to the rule's own tenant. The fact tables carry a
     * {@code tenant_id} (V1 convention), so a rule must never read another tenant's
     * rows: a tenant-owned rule alerting on the platform aggregate would fire on
     * data its operator cannot see, and cannot silence. Single-tenant deployments
     * (the v1 shape) are unaffected — every fact row carries the one seed tenant.
     * </p>
     */
    BigDecimal metric(String type, UUID tenantId, String scopeJson) {
        MapSqlParameterSource tenant = new MapSqlParameterSource("tenantId", tenantId);
        return switch (type) {
            case "USAGE_MISSING_RATE" -> ratio("""
                    SELECT COUNT(*) FILTER (WHERE usage_missing)::float / NULLIF(COUNT(*), 0)
                    FROM usage_event
                    WHERE tenant_id = :tenantId AND occurred_at >= now() - interval '1 hour'
                    """, tenant);
            case "UPSTREAM_ERROR_RATE" -> ratio("""
                    SELECT COUNT(*) FILTER (WHERE upstream_status_code IS NOT NULL
                            AND upstream_status_code NOT BETWEEN 200 AND 299)::float / NULLIF(COUNT(*), 0)
                    FROM usage_event
                    WHERE tenant_id = :tenantId AND occurred_at >= now() - interval '1 hour'
                    """, tenant);
            case "BALANCE_UNAVAILABLE" -> count("""
                    SELECT COUNT(*) FROM quota_snapshots
                    WHERE tenant_id = :tenantId AND source = 'UNAVAILABLE'
                            AND synced_at >= now() - interval '1 hour'
                    """, tenant);
            case "USAGE_SURGE" -> surge(tenantId);
            // F07 (#245): the gateway writes one drop fact per saturated report
            // window under the platform (seed) tenant; the metric is the number
            // of LOST usage events in the hour, not a ratio. A gateway that lost
            // nothing writes no rows, so the sum is zero and a rule with a
            // positive threshold stays quiet.
            case "USAGE_QUEUE_SATURATION" -> count("""
                    SELECT COALESCE(SUM(dropped), 0) FROM gateway_queue_signal
                    WHERE tenant_id = :tenantId AND occurred_at >= now() - interval '1 hour'
                    """, tenant);
            // ADR-0026 option D (#706): upstream throttling as its own COUNT. Only
            // rows the upstream actually answered count — a gateway-rejected quota
            // request never reaches upstream and carries no upstream status.
            case "UPSTREAM_RATE_LIMITED" -> count("""
                    SELECT COUNT(*) FROM usage_event
                    WHERE tenant_id = :tenantId AND occurred_at >= now() - interval '1 hour'
                            AND upstream_status_code = 429
                    """, tenant);
            // ADR-0026 option D (#706): peak per-key request count, i.e. "is one
            // key hogging the upstream". Grouped in SQL, never a metric label
            // (high-cardinality red line, GatewayMetricsFilter).
            case "KEY_REQUEST_RATE" -> {
                TopKey top = topKeyOfHour(tenantId);
                yield top != null ? BigDecimal.valueOf(top.requests()) : BigDecimal.ZERO;
            }
            case "BUDGET_THRESHOLD" -> budgetWatermark(tenantId, scopeJson);
            case "QUOTA_THRESHOLD" -> quotaWatermark(tenantId, scopeJson);
            default -> null; // event-driven notification types fire outside the scheduler
        };
    }

    /**
     * The quota rule's current-window watermark as a percentage (used / limit ×
     * 100); null when the scope is absent or the rule is disabled (nothing to alert
     * on).
     */
    private BigDecimal quotaWatermark(UUID tenantId, String scopeJson) {
        com.miqroera.miqrokey.controlplane.dto.QuotaRuleView view = quotaRuleView(tenantId, scopeJson);
        return view == null || view.status() != com.miqroera.miqrokey.domain.model.QuotaRuleStatus.ACTIVE
                ? null
                : view.usedPct();
    }

    /**
     * Epoch millis of the rule's current reset window (the watermark above was
     * computed for this window) — used as the dedupe scope so a rule fires once per
     * reset, not once per evaluation cycle.
     */
    private long quotaWindowEpoch(UUID tenantId, String scopeJson) {
        com.miqroera.miqrokey.controlplane.dto.QuotaRuleView view = quotaRuleView(tenantId, scopeJson);
        return view == null ? 0L : view.windowFrom().toEpochMilli();
    }

    /**
     * Floor {@code now} to the start of its {@code dedupeMinutes}-long bucket,
     * expressed as an epoch second. Bucketing on the epoch rather than on
     * wall-clock fields keeps the key stable across restarts and DST, and makes a
     * bucket boundary a fixed instant rather than "whenever the local calendar
     * rolled".
     *
     * <p>
     * A day divides evenly into any minute count up to 1440, so the common choices
     * (5, 15, 60, 1440) land on tidy boundaries; an odd interval is still exact, it
     * just does not align with midnight.
     * </p>
     */
    static long dedupeBucket(Instant now, int dedupeMinutes) {
        long unitSeconds = Math.max(1L, (long) dedupeMinutes) * 60L;
        long epochSecond = now.getEpochSecond();
        // Floor, not truncation: a pre-1970 instant must not round toward zero.
        return Math.floorDiv(epochSecond, unitSeconds) * unitSeconds;
    }

    private com.miqroera.miqrokey.controlplane.dto.QuotaRuleView quotaRuleView(UUID tenantId, String scopeJson) {
        try {
            JsonNode node = objectMapper.readTree(scopeJson);
            String quotaRuleId = node.path("quotaRuleId").asText(null);
            if (quotaRuleId == null) {
                return null;
            }
            UUID id = UUID.fromString(quotaRuleId);
            return quotaRuleService.view(tenantId, id);
        } catch (Exception e) {
            return null; // malformed scope — nothing to alert
        }
    }

    /**
     * The project's current-month budget watermark as a percentage (spent / amount
     * × 100); null when the scope is absent or the project has no budget for this
     * month (nothing to alert on).
     */
    private BigDecimal budgetWatermark(UUID tenantId, String scopeJson) {
        try {
            JsonNode node = objectMapper.readTree(scopeJson);
            String projectId = node.path("projectId").asText(null);
            if (projectId == null) {
                return null;
            }
            com.miqroera.miqrokey.controlplane.dto.BudgetView view = budgetService.view(tenantId,
                    UUID.fromString(projectId), YearMonth.now().toString());
            return "ACTIVE".equals(view.status()) ? view.spentPct() : null;
        } catch (Exception e) {
            return null; // malformed scope or no budget yet — nothing to alert
        }
    }

    /**
     * The busiest key of the rolling hour, for KEY_REQUEST_RATE and its
     * attribution.
     */
    private record TopKey(UUID keyId, String keyName, long requests) {
    }

    /**
     * Highest request count over one key in the rolling hour; null when the hour
     * has no events. Ties break on the key id so the metric is deterministic (two
     * keys with the same count must not make the alert flap between names).
     */
    private TopKey topKeyOfHour(UUID tenantId) {
        List<TopKey> rows = jdbc.query("""
                SELECT ue.virtual_key_id AS key_id, vk.name AS key_name, COUNT(*) AS requests
                FROM usage_event ue
                LEFT JOIN virtual_keys vk ON vk.id = ue.virtual_key_id
                WHERE ue.tenant_id = :tenantId AND ue.occurred_at >= now() - interval '1 hour'
                GROUP BY ue.virtual_key_id, vk.name
                ORDER BY requests DESC, ue.virtual_key_id
                LIMIT 1
                """, new MapSqlParameterSource("tenantId", tenantId), (rs,
                rowNum) -> new TopKey((UUID) rs.getObject("key_id"), rs.getString("key_name"), rs.getLong("requests")));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private BigDecimal ratio(String sql, MapSqlParameterSource params) {
        Double value = jdbc.queryForObject(sql, params, Double.class);
        if (value == null || value.isNaN()) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP);
    }

    private BigDecimal count(String sql, MapSqlParameterSource params) {
        Long value = jdbc.queryForObject(sql, params, Long.class);
        return value != null ? BigDecimal.valueOf(value) : BigDecimal.ZERO;
    }

    private BigDecimal surge(UUID tenantId) {
        MapSqlParameterSource params = new MapSqlParameterSource("tenantId", tenantId);
        Long current = jdbc.queryForObject(
                "SELECT COUNT(*) FROM usage_event"
                        + " WHERE tenant_id = :tenantId AND occurred_at >= now() - interval '1 hour'",
                params, Long.class);
        Long previous = jdbc.queryForObject("SELECT COUNT(*) FROM usage_event WHERE tenant_id = :tenantId"
                + " AND occurred_at >= now() - interval '2 hours'" + " AND occurred_at < now() - interval '1 hour'",
                params, Long.class);
        if (previous == null || previous == 0) {
            return current != null && current > 0 ? BigDecimal.valueOf(100) : BigDecimal.ZERO;
        }
        return BigDecimal.valueOf(current).divide(BigDecimal.valueOf(previous), 4, RoundingMode.HALF_UP);
    }

    private static final RowMapper<AlertRuleService.AlertRule> RULE_ROW_MAPPER = (rs,
            rowNum) -> new AlertRuleService.AlertRule((UUID) rs.getObject("id"), (UUID) rs.getObject("tenant_id"),
                    rs.getString("name"), rs.getString("type"), rs.getString("scope_json"),
                    rs.getObject("threshold", BigDecimal.class), rs.getInt("dedupe_minutes"), rs.getBoolean("enabled"),
                    (UUID) rs.getObject("webhook_endpoint_id"), rs.getLong("version"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at").toInstant() : null);
}
