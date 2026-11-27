package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.controlplane.dto.UsagePriceBackfillResult;
import com.miqroera.miqrokey.domain.service.AuditService;
import com.miqroera.miqrokey.domain.usage.UsageStatsAggregator;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Freezes the price basis onto existing usage rows (#710 / F21-A).
 *
 * <p>
 * Cost used to be computed at read time from <em>current</em> prices, so
 * editing a price changed the cost of history. This job stamps each historical
 * row with the prices that were in effect <b>when the event occurred</b>
 * ({@code price_snapshot.effective_from <= usage_event.occurred_at}), which is
 * what makes reported history stable and replayable.
 * </p>
 *
 * <p>
 * The distinction that matters most is <b>"unknown" vs "free"</b>: a row whose
 * price cannot be reconstructed is marked {@code UNAVAILABLE} with the price
 * columns left NULL. It is never written as a zero unit price — "we could not
 * determine the price" and "this was free" are different audit facts, and
 * collapsing them would silently understate historical spend.
 * </p>
 *
 * <p>
 * Rows are selected by {@code price_status IS NULL} ("not yet evaluated"), so
 * the job is idempotent and re-runnable: a second pass over the same window
 * finds nothing to do. It deliberately does <em>not</em> re-price rows that
 * already carry a status, including {@code UNAVAILABLE} ones — re-running must
 * not be able to revise a decision that was already made.
 * </p>
 *
 * <p>
 * Two further passes bring already-stamped rows up to date, because the
 * stamping pass can never revisit one: one completes a {@code base_cost_amount}
 * that was never written (#771), the other brings a verdict the rule has since
 * moved past back in line (#777). Both derive from the prices the row already
 * froze — no price lookup, no amount rewritten.
 * </p>
 */
@Service
public class UsagePriceBackfillService {

    private static final Logger LOG = LoggerFactory.getLogger(UsagePriceBackfillService.class);

    private static final Duration MAX_WINDOW = Duration.ofDays(93);
    private static final int BATCH = 500;

    /**
     * Prices as of each row's own {@code occurred_at}, banded by the cumulative
     * volume at that moment (#1498).
     *
     * <p>
     * The tie-break ({@code effective_from DESC, id DESC}) is the same rule
     * {@code PriceSnapshotRepositoryImpl} applies. Expressing it twice is a real
     * drift risk, so {@code UsagePriceBackfillIntegrationTest} cross-checks this
     * statement's verdict against the repository for the same rows — the test, not
     * a comment, is what keeps the two honest.
     * </p>
     *
     * <p>
     * <b>Band selection.</b> A tiered provider charges "the first N tokens at one
     * rate, the rest at another", so a price row is only the right price for an
     * event if the volume observed up to and including that event falls in its
     * band. {@code events} therefore computes, per (tenant, product, model), a
     * running sum of each token dimension ordered by {@code (occurred_at, id)} —
     * the same left-closed right-open reading V8 uses for usage windows: an event
     * whose own tokens bring the total to N is priced by the band containing N. The
     * cumulative must cover <b>every</b> row in the window, not only the unpriced
     * batch: the tokens of already-stamped rows are part of the volume the provider
     * metered, so they are summed in {@code events} and only then narrowed to the
     * {@code price_status IS NULL} rows in {@code targets}.
     * </p>
     *
     * <p>
     * Each LATERAL keeps only rows whose band covers the row's cumulative volume (a
     * flat row — both tier columns NULL — covers every volume and remains the
     * fallback, exactly as before V79), then applies the usual newest-effective
     * tie-break. When no row covers the volume and none is flat, the join yields
     * NULL prices: the row is stamped {@code UNAVAILABLE} rather than borrowing a
     * neighbouring band's number, the same "unknown is not zero" discipline the
     * status column already encodes.
     * </p>
     *
     * <p>
     * <b>Per-call dimensions (ADR-0028 D2/D8).</b> The two per-call joins are
     * product-level: they match the row's model or the wildcard {@code '*'} and
     * order an exact model match first, then the usual
     * {@code effective_from DESC, id DESC} tie-break. Per-call rows are always flat
     * (V83 CHECK), so no band condition applies. Their prices, counts and
     * currencies feed the same decision and frozen columns as the token dimensions.
     * </p>
     *
     * <p>
     * <b>Cost.</b> The running sums are computed over the whole window on every
     * batch, so a window is scanned once per 500 stamped rows rather than once per
     * pass. That is the price of O(n log n) instead of a per-row correlated
     * subquery; with the single-tenant deployment size (50 accounts, 93-day window
     * cap) it is the right trade, and the reconcile pass runs on 48-hour windows.
     * If a future deployment makes the window scan dominant, hoist the cumulative
     * into a temp table once per {@link #backfill} call — the sums do not change as
     * rows are stamped (stamping never alters token columns).
     * </p>
     */
    private static final String SELECT_BATCH = """
            WITH events AS (
                SELECT ue.id, ue.tenant_id, ue.provider_product_id, ue.model_id, ue.occurred_at, ue.price_status,
                       COALESCE(ue.input_tokens, ue.prompt_tokens) AS input_tokens,
                       COALESCE(ue.output_tokens, ue.completion_tokens) AS output_tokens,
                       ue.cache_read_input_tokens, ue.cache_creation_input_tokens,
                       ue.web_search_calls, ue.web_fetch_calls, ue.server_tool_calls,
                       SUM(COALESCE(ue.input_tokens, ue.prompt_tokens, 0)) OVER event_order  AS input_cumulative,
                       SUM(COALESCE(ue.output_tokens, ue.completion_tokens, 0)) OVER event_order
                           AS output_cumulative,
                       SUM(COALESCE(ue.cache_read_input_tokens, 0)) OVER event_order
                           AS cache_read_cumulative,
                       SUM(COALESCE(ue.cache_creation_input_tokens, 0)) OVER event_order
                           AS cache_creation_cumulative
                  FROM usage_event ue
                 WHERE ue.tenant_id = :tenantId
                   AND ue.occurred_at >= :from AND ue.occurred_at < :to
                WINDOW event_order AS (
                    PARTITION BY ue.tenant_id, ue.provider_product_id, ue.model_id
                    ORDER BY ue.occurred_at, ue.id
                    ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)
            ),
            targets AS (
                SELECT id, provider_product_id, model_id, occurred_at,
                       input_tokens, output_tokens, cache_read_input_tokens, cache_creation_input_tokens,
                       web_search_calls, web_fetch_calls, server_tool_calls,
                       input_cumulative, output_cumulative, cache_read_cumulative, cache_creation_cumulative
                  FROM events
                 WHERE price_status IS NULL
                 ORDER BY occurred_at, id
                 LIMIT :limit
            )
            SELECT t.id,
                   t.input_tokens, t.output_tokens, t.cache_read_input_tokens, t.cache_creation_input_tokens,
                   t.web_search_calls, t.web_fetch_calls, t.server_tool_calls,
                   i.unit_price  AS price_input,
                   o.unit_price  AS price_output,
                   cr.unit_price AS price_cache_read,
                   cc.unit_price AS price_cache_creation,
                   ws.unit_price AS price_web_search_call,
                   wf.unit_price AS price_web_fetch_call,
                   i.currency  AS currency_input,
                   o.currency  AS currency_output,
                   cr.currency AS currency_cache_read,
                   cc.currency AS currency_cache_creation,
                   ws.currency AS currency_web_search_call,
                   wf.currency AS currency_web_fetch_call,
                   COALESCE(i.source, o.source, cr.source, cc.source, ws.source, wf.source)      AS price_source,
                   COALESCE(i.effective_from, o.effective_from, cr.effective_from, cc.effective_from,
                            ws.effective_from, wf.effective_from)                                AS price_effective_from
              FROM targets t
              LEFT JOIN LATERAL (SELECT ps.unit_price, ps.currency, ps.source, ps.effective_from
                                   FROM price_snapshot ps
                                  WHERE ps.provider_product_id = t.provider_product_id
                                    AND ps.model_id = t.model_id AND ps.price_dimension = 'INPUT'
                                    AND ps.effective_from <= t.occurred_at
                                    AND (ps.tier_from_tokens IS NULL
                                         OR (ps.tier_from_tokens <= t.input_cumulative
                                             AND (ps.tier_to_tokens IS NULL
                                                  OR t.input_cumulative < ps.tier_to_tokens)))
                                  ORDER BY ps.effective_from DESC,
                                           (ps.tier_from_tokens IS NULL),
                                           ps.tier_from_tokens DESC NULLS LAST,
                                           ps.id DESC LIMIT 1) i ON TRUE
              LEFT JOIN LATERAL (SELECT ps.unit_price, ps.currency, ps.source, ps.effective_from
                                   FROM price_snapshot ps
                                  WHERE ps.provider_product_id = t.provider_product_id
                                    AND ps.model_id = t.model_id AND ps.price_dimension = 'OUTPUT'
                                    AND ps.effective_from <= t.occurred_at
                                    AND (ps.tier_from_tokens IS NULL
                                         OR (ps.tier_from_tokens <= t.output_cumulative
                                             AND (ps.tier_to_tokens IS NULL
                                                  OR t.output_cumulative < ps.tier_to_tokens)))
                                  ORDER BY ps.effective_from DESC,
                                           (ps.tier_from_tokens IS NULL),
                                           ps.tier_from_tokens DESC NULLS LAST,
                                           ps.id DESC LIMIT 1) o ON TRUE
              LEFT JOIN LATERAL (SELECT ps.unit_price, ps.currency, ps.source, ps.effective_from
                                   FROM price_snapshot ps
                                  WHERE ps.provider_product_id = t.provider_product_id
                                    AND ps.model_id = t.model_id AND ps.price_dimension = 'CACHE_READ'
                                    AND ps.effective_from <= t.occurred_at
                                    AND (ps.tier_from_tokens IS NULL
                                         OR (ps.tier_from_tokens <= t.cache_read_cumulative
                                             AND (ps.tier_to_tokens IS NULL
                                                  OR t.cache_read_cumulative < ps.tier_to_tokens)))
                                  ORDER BY ps.effective_from DESC,
                                           (ps.tier_from_tokens IS NULL),
                                           ps.tier_from_tokens DESC NULLS LAST,
                                           ps.id DESC LIMIT 1) cr ON TRUE
              LEFT JOIN LATERAL (SELECT ps.unit_price, ps.currency, ps.source, ps.effective_from
                                   FROM price_snapshot ps
                                  WHERE ps.provider_product_id = t.provider_product_id
                                    AND ps.model_id = t.model_id AND ps.price_dimension = 'CACHE_CREATION'
                                    AND ps.effective_from <= t.occurred_at
                                    AND (ps.tier_from_tokens IS NULL
                                         OR (ps.tier_from_tokens <= t.cache_creation_cumulative
                                             AND (ps.tier_to_tokens IS NULL
                                                  OR t.cache_creation_cumulative < ps.tier_to_tokens)))
                                  ORDER BY ps.effective_from DESC,
                                           (ps.tier_from_tokens IS NULL),
                                           ps.tier_from_tokens DESC NULLS LAST,
                                           ps.id DESC LIMIT 1) cc ON TRUE
              LEFT JOIN LATERAL (SELECT ps.unit_price, ps.currency, ps.source, ps.effective_from
                                   FROM price_snapshot ps
                                  WHERE ps.provider_product_id = t.provider_product_id
                                    AND ps.model_id IN (t.model_id, '*')
                                    AND ps.price_dimension = 'WEB_SEARCH_CALL'
                                    AND ps.effective_from <= t.occurred_at
                                  ORDER BY (ps.model_id = t.model_id) DESC,
                                           ps.effective_from DESC,
                                           ps.id DESC LIMIT 1) ws ON TRUE
              LEFT JOIN LATERAL (SELECT ps.unit_price, ps.currency, ps.source, ps.effective_from
                                   FROM price_snapshot ps
                                  WHERE ps.provider_product_id = t.provider_product_id
                                    AND ps.model_id IN (t.model_id, '*')
                                    AND ps.price_dimension = 'WEB_FETCH_CALL'
                                    AND ps.effective_from <= t.occurred_at
                                  ORDER BY (ps.model_id = t.model_id) DESC,
                                           ps.effective_from DESC,
                                           ps.id DESC LIMIT 1) wf ON TRUE
            """;

    /**
     * The six priced dimensions, each with its unit (ADR-0028 D5/D8) and the
     * per-dimension currency column {@link #stampRow} reads.
     *
     * <p>
     * One list, used by the status decision and the base-cost sum, because the rule
     * it encodes is easy to get subtly wrong in two places at once: <b>a dimension
     * takes part only if the event actually carries usage for it.</b> An event with
     * no cache_creation tokens is COMPLETE even though we hold no cache_creation
     * price — that dimension never entered the calculation. The per-call dimensions
     * follow the same rule with their own counters ({@code NULL} = not reported).
     * </p>
     *
     * <p>
     * {@code perMillion} is what keeps the two units apart: token dimensions are
     * {@code count × price / 1e6}; per-call dimensions are {@code calls × price}
     * as-is. {@link #baseCost} sums each unit group separately — the old
     * sum-then-divide-once shape would silently divide a per-call price by a
     * million.
     * </p>
     */
    private static final List<Dimension> DIMENSIONS = List.of(
            new Dimension("input", "inputTokens", true, "currencyInput"),
            new Dimension("output", "outputTokens", true, "currencyOutput"),
            new Dimension("cacheRead", "cacheReadTokens", true, "currencyCacheRead"),
            new Dimension("cacheCreation", "cacheCreationTokens", true, "currencyCacheCreation"),
            new Dimension("webSearchCall", "webSearchCalls", false, "currencyWebSearchCall"),
            new Dimension("webFetchCall", "webFetchCalls", false, "currencyWebFetchCall"));

    private record Dimension(String priceKey, String countKey, boolean perMillion, String currencyKey) {
    }

    private static final String UPDATE_ROW = """
            UPDATE usage_event
               SET price_input = :input, price_output = :output, price_cache_read = :cacheRead,
                   price_cache_creation = :cacheCreation,
                   price_web_search_call = :webSearchCall, price_web_fetch_call = :webFetchCall,
                   price_currency = :currency,
                   price_effective_from = :effectiveFrom, price_source = :source, price_status = :status,
                   base_cost_amount = :baseCost
             WHERE id = :id AND tenant_id = :tenantId AND price_status IS NULL
            """;

    /**
     * Rows that were stamped before {@code base_cost_amount} existed (#771).
     *
     * <p>
     * V66 added the column, but the stamping pass only selects rows with
     * {@code price_status IS NULL} — so everything evaluated earlier kept a NULL
     * base cost, and no number of re-runs could repair it. Those rows are exactly
     * what this pass targets: already stamped, still missing their amount.
     * </p>
     *
     * <p>
     * The predicate mirrors {@link #baseCost} on purpose, and has to: a row is
     * derivable exactly when some dimension both carries usage and holds a frozen
     * price. An over-inclusive selection would be <em>unsound</em> rather than
     * merely wasteful — {@code LIMIT} plus {@code ORDER BY} would let underivable
     * rows fill a batch, and the pass would stop with derivable rows still stranded
     * behind them. {@code UNAVAILABLE} rows are excluded by status rather than by a
     * sentinel: their NULL is a recorded fact, not an omission.
     * </p>
     */
    private static final String SELECT_BASE_COST_BATCH = """
            SELECT ue.id,
                   COALESCE(ue.input_tokens, ue.prompt_tokens)      AS input_tokens,
                   COALESCE(ue.output_tokens, ue.completion_tokens) AS output_tokens,
                   ue.cache_read_input_tokens, ue.cache_creation_input_tokens,
                   ue.web_search_calls, ue.web_fetch_calls, ue.server_tool_calls,
                   ue.price_input, ue.price_output, ue.price_cache_read, ue.price_cache_creation,
                   ue.price_web_search_call, ue.price_web_fetch_call,
                   ue.price_currency, ue.price_source, ue.price_effective_from
              FROM usage_event ue
             WHERE ue.tenant_id = :tenantId
               AND ue.occurred_at >= :from AND ue.occurred_at < :to
               AND ue.price_status IN ('COMPLETE', 'PARTIAL')
               AND ue.base_cost_amount IS NULL
               AND ((COALESCE(ue.input_tokens, ue.prompt_tokens, 0) <> 0 AND ue.price_input IS NOT NULL)
                    OR (COALESCE(ue.output_tokens, ue.completion_tokens, 0) <> 0 AND ue.price_output IS NOT NULL)
                    OR (COALESCE(ue.cache_read_input_tokens, 0) <> 0 AND ue.price_cache_read IS NOT NULL)
                    OR (COALESCE(ue.cache_creation_input_tokens, 0) <> 0 AND ue.price_cache_creation IS NOT NULL)
                    OR (COALESCE(ue.web_search_calls, 0) <> 0 AND ue.price_web_search_call IS NOT NULL)
                    OR (COALESCE(ue.web_fetch_calls, 0) <> 0 AND ue.price_web_fetch_call IS NOT NULL))
             ORDER BY ue.occurred_at, ue.id
             LIMIT :limit
            """;

    /**
     * Completes the base cost of an already-evaluated row (#771).
     *
     * <p>
     * It writes <b>only</b> {@code base_cost_amount}. The frozen prices and the
     * status are a decision already on the record, and this pass must not be able
     * to revise one — it exists because the column was added after those decisions
     * were made. {@code base_cost_amount IS NULL} in the predicate is what keeps
     * the statement idempotent.
     * </p>
     */
    private static final String FILL_BASE_COST = """
            UPDATE usage_event
               SET base_cost_amount = :baseCost
             WHERE id = :id AND tenant_id = :tenantId AND base_cost_amount IS NULL
            """;

    /**
     * Already-stamped rows in the window, walked with a keyset cursor (#777).
     *
     * <p>
     * This pass is a <b>scan</b>, not a work queue. Whether a row's stored verdict
     * is stale depends on the rule in force <em>now</em>, which only
     * {@link #classify} knows — so the pass has to look at every stamped row rather
     * than ask SQL for "the ones that need work". That rules out the
     * select-work/re-query shape the other two passes use: with a {@code LIMIT} and
     * no cursor, a page of already-correct rows ends the scan and strands the stale
     * ones behind them — the same trap #771 hit, one level up.
     * </p>
     *
     * <p>
     * The stored verdict is selected alongside the frozen basis because the
     * comparison needs both; the decision itself is still made in Java, so the rule
     * stays in exactly one place.
     * </p>
     */
    private static final String RECLASSIFY_BATCH = """
            SELECT ue.id,
                   COALESCE(ue.input_tokens, ue.prompt_tokens)      AS input_tokens,
                   COALESCE(ue.output_tokens, ue.completion_tokens) AS output_tokens,
                   ue.cache_read_input_tokens, ue.cache_creation_input_tokens,
                   ue.web_search_calls, ue.web_fetch_calls, ue.server_tool_calls,
                   ue.price_input, ue.price_output, ue.price_cache_read, ue.price_cache_creation,
                   ue.price_web_search_call, ue.price_web_fetch_call,
                   ue.price_currency, ue.price_source, ue.price_effective_from,
                   ue.price_status, ue.occurred_at
              FROM usage_event ue
             WHERE ue.tenant_id = :tenantId
               AND ue.occurred_at >= :from AND ue.occurred_at < :to
               AND ue.price_status IS NOT NULL
               AND (ue.occurred_at > :cursorAt OR (ue.occurred_at = :cursorAt AND ue.id > :cursorId))
             ORDER BY ue.occurred_at, ue.id
             LIMIT :limit
            """;

    /**
     * Rewrites one stored verdict (#777).
     *
     * <p>
     * It sets <b>only</b> {@code price_status}. The frozen prices and
     * {@code base_cost_amount} are facts about the event and stay untouched: a
     * verdict is a <em>derivation</em> from those facts, which is the whole reason
     * it can be recomputed — whereas the amount is a fact that only ever gets
     * <em>filled</em>, never rewritten (#771). {@code IS DISTINCT FROM} keeps the
     * statement idempotent and stops it churning rows the current rule already
     * agrees with.
     * </p>
     */
    private static final String RECLASSIFY_ROW = """
            UPDATE usage_event
               SET price_status = :status
             WHERE id = :id AND tenant_id = :tenantId AND price_status IS DISTINCT FROM :status
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;

    public UsagePriceBackfillService(NamedParameterJdbcTemplate jdbc, AuditService auditService) {
        this.jdbc = jdbc;
        this.auditService = auditService;
    }

    /**
     * Stamps the frozen price basis onto every not-yet-evaluated row in the window.
     *
     * @throws ApiException
     *             {@code BAD_REQUEST} for an invalid or overly wide window
     */
    @Transactional
    public UsagePriceBackfillResult backfill(UUID tenantId, UUID adminId, Instant from, Instant to, String requestId) {
        validateWindow(from, to);
        long complete = 0;
        long partial = 0;
        long unavailable = 0;
        long mixedCurrency = 0;
        long scanned = 0;

        while (true) {
            List<Map<String, Object>> batch = jdbc.query(SELECT_BATCH, window(tenantId, from, to),
                    UsagePriceBackfillService::stampRow);
            if (batch.isEmpty()) {
                break;
            }
            for (Map<String, Object> row : batch) {
                // D6: one row can freeze exactly one currency. Mixed currencies are
                // neither converted nor silently resolved to the first one — the row is
                // UNAVAILABLE and no price basis is written for it.
                boolean mixed = hasMixedCurrency(row);
                String status = mixed ? "UNAVAILABLE" : classify(row);
                if ("COMPLETE".equals(status)) {
                    complete++;
                } else if ("PARTIAL".equals(status)) {
                    partial++;
                } else {
                    unavailable++;
                }
                if (mixed) {
                    mixedCurrency++;
                }
                stamp(tenantId, row, status, !mixed);
                scanned++;
            }
        }
        long reclassified = reclassifyStampedRows(tenantId, from, to);
        long baseCostFilled = fillBaseCost(tenantId, from, to);

        UsagePriceBackfillResult result = new UsagePriceBackfillResult(scanned, complete, partial, unavailable,
                mixedCurrency, baseCostFilled, reclassified);
        LOG.info(
                "Usage price backfill {}..{}: scanned={} complete={} partial={} unavailable={} mixedCurrency={} "
                        + "baseCostFilled={} reclassified={}",
                from, to, result.scanned(), result.complete(), result.partial(), result.unavailable(),
                result.mixedCurrency(), result.baseCostFilled(), result.reclassified());
        auditService.record(tenantId, adminId, "USAGE_PRICE_BACKFILL", "USAGE_EVENT", null,
                "{\"from\":\"" + from + "\",\"to\":\"" + to + "\",\"scanned\":" + result.scanned() + ",\"complete\":"
                        + result.complete() + ",\"partial\":" + result.partial() + ",\"unavailable\":"
                        + result.unavailable() + ",\"mixedCurrency\":" + result.mixedCurrency() + ",\"baseCostFilled\":"
                        + result.baseCostFilled() + ",\"reclassified\":" + result.reclassified() + "}",
                requestId);
        return result;
    }

    /**
     * Brings the stored verdicts of already-stamped rows back in line with the rule
     * that is in force now (#777).
     *
     * <p>
     * The stamping pass only ever selects rows that have not been evaluated, so a
     * row stamped under an older rule keeps that verdict for good. One deployment
     * was left with 4027 rows saying {@code PARTIAL} long after the rule had
     * stopped meaning that — and a reader querying the column cannot tell such a
     * row from a freshly stamped one, so the stale label is simply wrong data, not
     * a second calibre.
     * </p>
     *
     * <p>
     * Only the verdict moves. The frozen prices and the amount are facts about the
     * event; the verdict is derived from them, which is why recomputing it revises
     * no decision that ever moved money.
     * </p>
     *
     * @return how many rows carried a verdict the current rule disagrees with
     */
    private long reclassifyStampedRows(UUID tenantId, Instant from, Instant to) {
        long reclassified = 0;
        Instant cursorAt = Instant.EPOCH;
        UUID cursorId = new UUID(0L, 0L);
        while (true) {
            List<Map<String, Object>> batch = jdbc.query(RECLASSIFY_BATCH,
                    new MapSqlParameterSource("tenantId", tenantId).addValue("from", Timestamp.from(from))
                            .addValue("to", Timestamp.from(to)).addValue("limit", BATCH)
                            .addValue("cursorAt", Timestamp.from(cursorAt)).addValue("cursorId", cursorId),
                    UsagePriceBackfillService::stampedRow);
            if (batch.isEmpty()) {
                break;
            }
            for (Map<String, Object> row : batch) {
                String status = classify(row);
                if (!status.equals(row.get("storedStatus"))) {
                    reclassified += jdbc.update(RECLASSIFY_ROW, new MapSqlParameterSource("status", status)
                            .addValue("id", row.get("id")).addValue("tenantId", tenantId));
                }
                cursorAt = (Instant) row.get("occurredAt");
                cursorId = (UUID) row.get("id");
            }
            if (batch.size() < BATCH) {
                break;
            }
        }
        return reclassified;
    }

    /**
     * Fills in {@code base_cost_amount} on rows stamped before the column existed
     * (#771).
     *
     * <p>
     * Derives the amount from the prices the row <em>already froze</em> — no price
     * lookup, no status change — so it can only complete a record, never revise
     * one. Re-running is a no-op.
     * </p>
     *
     * <p>
     * Each pass either fills at least one row, which strictly shrinks the candidate
     * set, or it stops. That is what bounds the loop: a row that derived to NULL
     * would stay a candidate forever, so the selection is written to admit exactly
     * the rows {@link #baseCost} can price, and the "no progress" exit guards the
     * invariant if the two ever drift apart.
     * </p>
     *
     * @return how many rows were filled
     */
    private long fillBaseCost(UUID tenantId, Instant from, Instant to) {
        long filled = 0;
        while (true) {
            List<Map<String, Object>> batch = jdbc.query(SELECT_BASE_COST_BATCH, window(tenantId, from, to),
                    UsagePriceBackfillService::frozenRow);
            if (batch.isEmpty()) {
                break;
            }
            long updated = 0;
            for (Map<String, Object> row : batch) {
                BigDecimal baseCost = baseCost(row);
                if (baseCost == null) {
                    continue;
                }
                updated += jdbc.update(FILL_BASE_COST, new MapSqlParameterSource("baseCost", baseCost)
                        .addValue("id", row.get("id")).addValue("tenantId", tenantId));
            }
            filled += updated;
            if (updated == 0) {
                break;
            }
        }
        return filled;
    }

    private static MapSqlParameterSource window(UUID tenantId, Instant from, Instant to) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("from", Timestamp.from(from))
                .addValue("to", Timestamp.from(to)).addValue("limit", BATCH);
    }

    /**
     * The frozen-price row shape the completion and reclassify passes read.
     *
     * <p>
     * A plain map, not {@code Map.of}: an unpriced dimension is legitimately null,
     * and {@code Map.of} rejects null values outright.
     * </p>
     */
    private static Map<String, Object> baseRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getObject("id", UUID.class));
        row.put("input", rs.getObject("price_input"));
        row.put("output", rs.getObject("price_output"));
        row.put("cacheRead", rs.getObject("price_cache_read"));
        row.put("cacheCreation", rs.getObject("price_cache_creation"));
        row.put("webSearchCall", rs.getObject("price_web_search_call"));
        row.put("webFetchCall", rs.getObject("price_web_fetch_call"));
        row.put("inputTokens", rs.getObject("input_tokens", Long.class));
        row.put("outputTokens", rs.getObject("output_tokens", Long.class));
        row.put("cacheReadTokens", rs.getObject("cache_read_input_tokens", Long.class));
        row.put("cacheCreationTokens", rs.getObject("cache_creation_input_tokens", Long.class));
        row.put("webSearchCalls", rs.getObject("web_search_calls", Long.class));
        row.put("webFetchCalls", rs.getObject("web_fetch_calls", Long.class));
        row.put("serverToolCalls", rs.getObject("server_tool_calls", Long.class));
        return row;
    }

    /**
     * {@link #baseRow} plus the row's frozen currency/source/effective summary,
     * read by the passes that only derive from already-frozen facts.
     */
    private static Map<String, Object> frozenRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = baseRow(rs, rowNum);
        row.put("currency", rs.getString("price_currency"));
        row.put("source", rs.getString("price_source"));
        row.put("effectiveFrom", rs.getTimestamp("price_effective_from"));
        return row;
    }

    /**
     * {@link #baseRow} plus the six per-dimension currencies (D6) and the source /
     * effective summary the stamp writes. The stamping pass cannot use one
     * {@code COALESCE}d currency column: it has to compare what the actually
     * selected price rows say, because "two currencies, one column" has no honest
     * answer.
     */
    private static Map<String, Object> stampRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = baseRow(rs, rowNum);
        row.put("currencyInput", rs.getString("currency_input"));
        row.put("currencyOutput", rs.getString("currency_output"));
        row.put("currencyCacheRead", rs.getString("currency_cache_read"));
        row.put("currencyCacheCreation", rs.getString("currency_cache_creation"));
        row.put("currencyWebSearchCall", rs.getString("currency_web_search_call"));
        row.put("currencyWebFetchCall", rs.getString("currency_web_fetch_call"));
        row.put("source", rs.getString("price_source"));
        row.put("effectiveFrom", rs.getTimestamp("price_effective_from"));
        return row;
    }

    /**
     * {@link #frozenRow} plus the two fields only the scan needs (#777): the
     * verdict already on the row, and the position the keyset cursor advances to.
     */
    private static Map<String, Object> stampedRow(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> row = frozenRow(rs, rowNum);
        row.put("storedStatus", rs.getString("price_status"));
        row.put("occurredAt", rs.getTimestamp("occurred_at").toInstant());
        return row;
    }

    /**
     * All participating dimensions priced → COMPLETE; some → PARTIAL; none →
     * UNAVAILABLE (ADR-0028 D5).
     *
     * <p>
     * Note what this does <em>not</em> do: it never substitutes a zero price. A
     * dimension with no price row stays NULL no matter which status the row gets. A
     * price row whose value is 0 is a different fact — the admin-confirmed "free"
     * price (ADR-0028 revision) — and is treated as priced here. The residual
     * between the reported tool total and the named kinds takes part as a dimension
     * that can never be priced, so a row with unknown tool usage is at most
     * PARTIAL.
     * </p>
     */
    private static String classify(Map<String, Object> row) {
        int participating = 0;
        int priced = 0;
        for (Dimension dimension : DIMENSIONS) {
            if (!participates(row, dimension.countKey())) {
                continue;
            }
            participating++;
            if (row.get(dimension.priceKey()) != null) {
                priced++;
            }
        }
        if (unknownToolCalls(row) > 0) {
            participating++;
        }
        // Nothing to price, or everything that took part was priced.
        if (participating == 0 || priced == participating) {
            return "COMPLETE";
        }
        return priced == 0 ? "UNAVAILABLE" : "PARTIAL";
    }

    /**
     * Whether a dimension took part: its counter was reported and is not zero.
     * {@code NULL} is "the provider did not report it", not "zero" (V82 semantics).
     */
    private static boolean participates(Map<String, Object> row, String countKey) {
        Object count = row.get(countKey);
        return count instanceof Long value && value != 0L;
    }

    /**
     * Unrecognised tool kinds: {@code server_tool_calls - named kinds}, clamped at
     * 0. A NULL total means no completeness witness, so the residual stays out of
     * the decision entirely (ADR-0028 D5). A provider whose named counters exceed
     * the total should not produce a negative gap; clamp and make it visible.
     */
    private static long unknownToolCalls(Map<String, Object> row) {
        if (!(row.get("serverToolCalls") instanceof Long total)) {
            return 0L;
        }
        long named = countOrZero(row.get("webSearchCalls")) + countOrZero(row.get("webFetchCalls"));
        long residual = total - named;
        if (residual < 0) {
            LOG.warn("usage_event {} reports {} named tool calls but a total of {}; clamping the residual to 0",
                    row.get("id"), named, total);
            return 0L;
        }
        return residual;
    }

    private static long countOrZero(Object count) {
        return count instanceof Long value ? value : 0L;
    }

    /**
     * D6: does this row's selected price basis span more than one non-null
     * currency? Only dimensions that took part count — an unused dimension's price
     * row cannot make the row unpriceable. Returns false when the basis is empty or
     * single.
     */
    private static boolean hasMixedCurrency(Map<String, Object> row) {
        Set<String> currencies = new LinkedHashSet<>();
        for (Dimension dimension : DIMENSIONS) {
            if (!participates(row, dimension.countKey()) || row.get(dimension.priceKey()) == null) {
                continue;
            }
            Object currency = row.get(dimension.currencyKey());
            if (currency instanceof String value && !value.isBlank()) {
                currencies.add(value);
            }
        }
        return currencies.size() > 1;
    }

    /**
     * The single currency of the price basis, taken from the first priced
     * participating dimension in {@link #DIMENSIONS} order. Only meaningful when
     * {@link #hasMixedCurrency} is false; returns null when nothing was priced.
     */
    private static String rowCurrency(Map<String, Object> row) {
        for (Dimension dimension : DIMENSIONS) {
            if (!participates(row, dimension.countKey()) || row.get(dimension.priceKey()) == null) {
                continue;
            }
            Object currency = row.get(dimension.currencyKey());
            if (currency instanceof String value && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /**
     * The event's base cost: the sum of its <b>priced</b> dimensions, or NULL when
     * nothing could be priced.
     *
     * <p>
     * The NULL is load-bearing and is not zero. {@code UNAVAILABLE} means no price
     * was in force when this happened, which is a different fact from "the price
     * was 0" — and a stored 0 would later read as "free". A 0 that came from an
     * actual price row is different: that is the admin-confirmed free price
     * (ADR-0028 revision) and is summed as a priced dimension contributing 0.
     * </p>
     *
     * <p>
     * The two units are summed separately (ADR-0028 D8): token products are divided
     * by 1e6 <b>once</b>, through the aggregator's {@code dividePerMillion} so the
     * stored amount and a summary cannot drift apart; per-call products are money
     * as they stand and are added <b>without</b> that division. Summing six
     * dimensions first and dividing once would make a six-yuan per-call amount six
     * millionths.
     * </p>
     */
    private static BigDecimal baseCost(Map<String, Object> row) {
        BigDecimal perMillion = BigDecimal.ZERO;
        BigDecimal perCall = BigDecimal.ZERO;
        boolean anyPriced = false;
        for (Dimension dimension : DIMENSIONS) {
            Object price = row.get(dimension.priceKey());
            if (price == null || !participates(row, dimension.countKey())) {
                continue;
            }
            anyPriced = true;
            BigDecimal amount = BigDecimal.valueOf((Long) row.get(dimension.countKey())).multiply((BigDecimal) price);
            if (dimension.perMillion()) {
                perMillion = perMillion.add(amount);
            } else {
                perCall = perCall.add(amount);
            }
        }
        return anyPriced ? UsageStatsAggregator.dividePerMillion(perMillion).add(perCall) : null;
    }

    /**
     * Freezes one row.
     *
     * @param freezePrices
     *            false for a mixed-currency row (D6): the row gets
     *            {@code UNAVAILABLE} with every price column, the currency, the
     *            source/effective summary and the amount left NULL. A price basis
     *            that cannot be expressed in one currency is no basis at all.
     */
    private void stamp(UUID tenantId, Map<String, Object> row, String status, boolean freezePrices) {
        Object effectiveFrom = freezePrices ? row.get("effectiveFrom") : null;
        jdbc.update(UPDATE_ROW,
                new MapSqlParameterSource().addValue("input", freezePrices ? row.get("input") : null)
                        .addValue("output", freezePrices ? row.get("output") : null)
                        .addValue("cacheRead", freezePrices ? row.get("cacheRead") : null)
                        .addValue("cacheCreation", freezePrices ? row.get("cacheCreation") : null)
                        .addValue("webSearchCall", freezePrices ? row.get("webSearchCall") : null)
                        .addValue("webFetchCall", freezePrices ? row.get("webFetchCall") : null)
                        .addValue("currency", freezePrices ? rowCurrency(row) : null)
                        .addValue("source", freezePrices ? row.get("source") : null)
                        .addValue("effectiveFrom", effectiveFrom == null ? null : (Timestamp) effectiveFrom)
                        .addValue("status", status).addValue("baseCost", freezePrices ? baseCost(row) : null)
                        .addValue("id", row.get("id")).addValue("tenantId", tenantId));
    }

    private static void validateWindow(Instant from, Instant to) {
        if (from == null || to == null || !from.isBefore(to)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TIME_RANGE_INVALID",
                    "The period is invalid: from must be strictly before to");
        }
        if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TIME_RANGE_TOO_WIDE",
                    "The period is wider than the maximum of " + MAX_WINDOW.toDays() + " days");
        }
    }
}
