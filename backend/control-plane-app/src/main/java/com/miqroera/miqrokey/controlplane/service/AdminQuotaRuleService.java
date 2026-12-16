package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.dto.QuotaRuleView;
import com.miqroera.miqrokey.controlplane.dto.ResourceDependency;
import com.miqroera.miqrokey.controlplane.dto.UpsertQuotaRuleRequest;
import com.miqroera.miqrokey.domain.model.Project;
import com.miqroera.miqrokey.domain.model.QuotaAction;
import com.miqroera.miqrokey.domain.model.QuotaPeriod;
import com.miqroera.miqrokey.domain.model.QuotaRule;
import com.miqroera.miqrokey.domain.model.QuotaRuleStatus;
import com.miqroera.miqrokey.domain.model.QuotaScopeType;
import com.miqroera.miqrokey.domain.model.User;
import com.miqroera.miqrokey.domain.model.VirtualKey;
import com.miqroera.miqrokey.domain.repository.ProjectRepository;
import com.miqroera.miqrokey.domain.repository.QuotaRuleRepository;
import com.miqroera.miqrokey.domain.repository.UserRepository;
import com.miqroera.miqrokey.domain.repository.VirtualKeyRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Usage quota plans (V23/V58, {@code quota_rules}, platform-middleware roadmap
 * "quota management" step): per scope (USER | PROJECT | VIRTUAL_KEY) limits of
 * a metric (TOKENS | REQUESTS | COST) per UTC period (DAILY | WEEKLY | MONTHLY
 * | YEARLY) with a warn threshold. The current-period watermark is computed at
 * read time from usage events through the shared aggregator; the derived level
 * follows the Tencent consumer-quota states (NORMAL / WARNING / NEAR_LIMIT /
 * EXCEEDED) and comes from the shared {@link QuotaWatermarks}. An exceeded rule
 * acts according to its {@code action}: ALERT only reports (default), REJECT
 * blocks the covered scope at the gateway (#684/ADR-0020). VIRTUAL_KEY rules
 * (ADR-0029) target one Virtual Key: the watermark is that key's usage across
 * all of its bound projects, and the gateway blocks that key alone.
 */
@Service
public class AdminQuotaRuleService {

    private static final int DEFAULT_WARN_PERCENT = 80;

    private final QuotaRuleRepository quotaRuleRepository;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final VirtualKeyRepository virtualKeyRepository;
    private final QuotaWatermarks watermarks;
    private final AuditService auditService;
    private final NamedParameterJdbcTemplate jdbc;

    public AdminQuotaRuleService(QuotaRuleRepository quotaRuleRepository, UserRepository userRepository,
            ProjectRepository projectRepository, VirtualKeyRepository virtualKeyRepository, QuotaWatermarks watermarks,
            AuditService auditService, NamedParameterJdbcTemplate jdbc) {
        this.quotaRuleRepository = quotaRuleRepository;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.virtualKeyRepository = virtualKeyRepository;
        this.watermarks = watermarks;
        this.auditService = auditService;
        this.jdbc = jdbc;
    }

    /** All quota rules with live watermarks for their current windows. */
    public List<QuotaRuleView> list(UUID tenantId) {
        return toViews(tenantId, quotaRuleRepository.findAllByTenant(tenantId));
    }

    /**
     * Rules that apply to the given user — the self-service visibility slice of the
     * admin list (F04): the plans set on their own account plus, since ADR-0029 §4
     * step 4, the VIRTUAL_KEY-scope plans on keys they own (a key rule the user
     * cannot see would 429 them with no visible reason). Watermarks and all; never
     * another user's, another project's or another tenant key's rules.
     */
    public List<QuotaRuleView> listForUser(UUID tenantId, UUID userId) {
        Set<UUID> ownKeyIds = virtualKeyRepository.findAllByTenantIdAndUserId(tenantId, userId).stream()
                .map(VirtualKey::id).collect(Collectors.toSet());
        List<QuotaRule> slice = quotaRuleRepository.findAllByTenant(tenantId).stream()
                .filter(rule -> switch (rule.scopeType()) {
                    case USER -> rule.scopeId().equals(userId);
                    case VIRTUAL_KEY -> ownKeyIds.contains(rule.scopeId());
                    case PROJECT -> false;
                }).toList();
        return toViews(tenantId, slice);
    }

    /**
     * One rule with its live watermark, or {@code null} when the tenant has no such
     * rule — the targeted lookup for callers that already know the rule id. Reading
     * a single rule must not render the tenant's other rules: every rendered rule
     * costs a live watermark over its own window (PH8b, mirrors
     * {@code AdminBudgetService.view}).
     */
    public QuotaRuleView view(UUID tenantId, UUID ruleId) {
        return quotaRuleRepository.findById(tenantId, ruleId).map(rule -> view(tenantId, rule)).orElse(null);
    }

    /**
     * Inserts or updates the plan keyed on (tenant, scope, metric, period). An
     * existing rule keeps its id, version bumps and created_at stays.
     */
    @Transactional
    public QuotaRuleView put(UUID tenantId, UUID adminId, UpsertQuotaRuleRequest request, String requestId) {
        requireScope(tenantId, request.scopeType(), request.scopeId());
        QuotaRuleStatus status = request.status() == null ? QuotaRuleStatus.ACTIVE : request.status();
        int warnPercent = request.warnPercent() == null ? DEFAULT_WARN_PERCENT : request.warnPercent();
        // Soft landing (#684): an omitted action keeps the alerting-only behaviour.
        QuotaAction exceededAction = request.action() == null ? QuotaAction.ALERT : request.action();
        QuotaRule existing = quotaRuleRepository
                .findByKey(tenantId, request.scopeType(), request.scopeId(), request.metric(), request.period())
                .orElse(null);
        Instant now = Instant.now();
        QuotaRule plan = new QuotaRule(existing == null ? UUID.randomUUID() : existing.id(), tenantId,
                request.scopeType(), request.scopeId(), request.metric(), request.period(), exceededAction,
                request.limitValue(), warnPercent, status, adminId, existing == null ? 0 : existing.version(), now,
                now);
        QuotaRule stored = quotaRuleRepository.upsert(plan);
        String action = existing == null ? "QUOTA_RULE_CREATE" : "QUOTA_RULE_UPDATE";
        auditService.record(tenantId, adminId, action, "QUOTA_RULE", stored.id(),
                auditSummary("scopeType", stored.scopeType().name(), "scopeId", stored.scopeId(), "metric",
                        stored.metric().name(), "period", stored.period().name(), "action", stored.action().name(),
                        "limit", stored.limitValue(), "warnPercent", stored.warnPercent(), "status",
                        stored.status().name()),
                requestId);
        return view(tenantId, stored);
    }

    /**
     * Deletes the rule. I21 (Tencent model-API delete semantics), mirroring
     * {@link WebhookEndpointService#delete}: a rule still referenced by a
     * {@code QUOTA_THRESHOLD} alert rule is NOT silently orphaned. The reference
     * lives in {@code alert_rules.scope_json->>'quotaRuleId'} — a jsonb field with
     * no foreign key — so nothing at the database level would stop the delete; the
     * alert rule would stay enabled and visible with its threshold while
     * {@link AlertEvaluator#quotaRuleView} resolves it to null forever, and it
     * could never fire again. The delete is refused with the referencing rules
     * until the references are released.
     */
    @Transactional
    public void delete(UUID tenantId, UUID adminId, UUID ruleId, String requestId) {
        QuotaRule rule = quotaRuleRepository.findById(tenantId, ruleId).orElseThrow(
                () -> new ApiException(HttpStatus.NOT_FOUND, "QUOTA_RULE_NOT_FOUND", "Quota rule not found"));
        List<ResourceDependency> dependents = jdbc.query("""
                SELECT id, name, enabled FROM alert_rules
                WHERE tenant_id = :tenantId AND scope_json ->> 'quotaRuleId' = :ruleId
                ORDER BY name
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("ruleId", ruleId.toString()),
                (rs, rowNum) -> new ResourceDependency("ALERT_RULE", (UUID) rs.getObject("id"), rs.getString("name"),
                        rs.getBoolean("enabled") ? "已启用" : "已停用"));
        if (!dependents.isEmpty()) {
            throw new ResourceInUseException("该配额规则被 " + dependents.size() + " 条告警规则引用，请先删除或改配这些告警规则。", dependents);
        }
        quotaRuleRepository.delete(tenantId, ruleId);
        auditService
                .record(tenantId, adminId, "QUOTA_RULE_DELETE", "QUOTA_RULE", ruleId,
                        auditSummary("scopeType", rule.scopeType().name(), "scopeId", rule.scopeId(), "metric",
                                rule.metric().name(), "period", rule.period().name(), "limit", rule.limitValue()),
                        requestId);
    }

    // -------------------------------------------------------------------

    private void requireScope(UUID tenantId, QuotaScopeType scopeType, UUID scopeId) {
        boolean exists = switch (scopeType) {
            case USER -> userRepository.findById(scopeId).filter(u -> u.tenantId().equals(tenantId)).isPresent();
            case PROJECT -> projectRepository.findById(scopeId).filter(p -> p.tenantId().equals(tenantId)).isPresent();
            // ADR-0029 D7: an existing-but-unroutable key is still a valid scope
            // (the rule is an audit fact); routability is the evaluator's concern.
            case VIRTUAL_KEY ->
                virtualKeyRepository.findById(scopeId).filter(k -> k.tenantId().equals(tenantId)).isPresent();
        };
        if (!exists) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SCOPE_NOT_FOUND",
                    "The quota scope does not exist in this tenant");
        }
    }

    private List<QuotaRuleView> toViews(UUID tenantId, List<QuotaRule> rules) {
        Set<UUID> keyIds = rules.stream().filter(r -> r.scopeType() == QuotaScopeType.VIRTUAL_KEY)
                .map(QuotaRule::scopeId).collect(Collectors.toSet());
        Set<UUID> routableKeyIds = VirtualKeyRoutability.routableKeyIds(jdbc, tenantId, keyIds, Instant.now());
        return rules.stream().map(rule -> view(tenantId, rule, routableKeyIds)).toList();
    }

    /**
     * Live watermark of the current UTC window — delegated to the shared
     * {@link QuotaWatermarks} so the page and the enforcement gate can never
     * disagree on the level (#684).
     */
    private QuotaRuleView view(UUID tenantId, QuotaRule rule) {
        Set<UUID> routableKeyIds = rule.scopeType() == QuotaScopeType.VIRTUAL_KEY
                ? VirtualKeyRoutability.routableKeyIds(jdbc, tenantId, Set.of(rule.scopeId()), Instant.now())
                : Set.of();
        return view(tenantId, rule, routableKeyIds);
    }

    private QuotaRuleView view(UUID tenantId, QuotaRule rule, Set<UUID> routableKeyIds) {
        QuotaWatermarks.Watermark watermark = watermarks.evaluate(tenantId, rule);
        ScopeInfo scope = scopeInfo(tenantId, rule.scopeType(), rule.scopeId());
        boolean scopeInactive = rule.scopeType() == QuotaScopeType.VIRTUAL_KEY
                && !routableKeyIds.contains(rule.scopeId());
        return new QuotaRuleView(rule.id(), rule.scopeType(), rule.scopeId(), scope.name(), scope.tag(), scopeInactive,
                rule.metric(), rule.period(), rule.action(), rule.limitValue(), rule.warnPercent(), rule.status(),
                watermark.used(), watermark.usedPct(), watermark.level(), watermark.pricingStatus(),
                watermark.unpriced(), watermark.from(), watermark.to(), rule.createdAt(), rule.updatedAt(),
                rule.version());
    }

    private ScopeInfo scopeInfo(UUID tenantId, QuotaScopeType scopeType, UUID scopeId) {
        return switch (scopeType) {
            case USER -> {
                User user = userRepository.findById(scopeId).filter(u -> u.tenantId().equals(tenantId)).orElse(null);
                yield new ScopeInfo(user == null ? null : user.displayName(), user == null ? null : user.username());
            }
            case PROJECT -> {
                Project project = projectRepository.findById(scopeId).filter(p -> p.tenantId().equals(tenantId))
                        .orElse(null);
                yield new ScopeInfo(project == null ? null : project.name(), project == null ? null : project.code());
            }
            case VIRTUAL_KEY -> {
                VirtualKey key = virtualKeyRepository.findById(scopeId).filter(k -> k.tenantId().equals(tenantId))
                        .orElse(null);
                // name is nullable on virtual_keys; the display prefix is always
                // present and is what the console uses to identify a key.
                yield new ScopeInfo(key == null ? null : key.name() == null ? key.displayPrefix() : key.name(),
                        key == null ? null : key.displayPrefix());
            }
        };
    }

    private record ScopeInfo(String name, String tag) {
    }

    /** UTC calendar slice for the period: day / week (Mon-start) / month / year. */
    static Window window(QuotaPeriod period) {
        return window(period, LocalDate.now(ZoneOffset.UTC));
    }

    static Window window(QuotaPeriod period, LocalDate today) {
        LocalDate fromDate = switch (period) {
            case DAILY -> today;
            case WEEKLY -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case MONTHLY -> today.withDayOfMonth(1);
            case YEARLY -> today.withDayOfYear(1);
        };
        LocalDate toDate = switch (period) {
            case DAILY -> fromDate.plusDays(1);
            case WEEKLY -> fromDate.plusWeeks(1);
            case MONTHLY -> fromDate.plusMonths(1);
            case YEARLY -> fromDate.plusYears(1);
        };
        return new Window(fromDate.atStartOfDay(ZoneOffset.UTC).toInstant(),
                toDate.atStartOfDay(ZoneOffset.UTC).toInstant());
    }

    record Window(Instant from, Instant to) {
    }

    private static String auditSummary(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(kv[i]).append("\":");
            Object v = kv[i + 1];
            if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else {
                sb.append('"').append(v).append('"');
            }
        }
        return sb.append('}').toString();
    }
}
