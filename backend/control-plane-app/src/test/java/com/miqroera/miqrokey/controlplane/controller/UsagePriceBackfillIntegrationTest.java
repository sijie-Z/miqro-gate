package com.miqroera.miqrokey.controlplane.controller;

import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.controller.AdminProviderApiIntegrationTest.BootstrapHelper;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import com.miqroera.miqrokey.controlplane.service.UsagePriceBackfillService;
import com.miqroera.miqrokey.domain.repository.PriceSnapshotRepository;
import com.miqroera.miqrokey.domain.usage.PriceDimension;
import jakarta.servlet.http.Cookie;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Freezing the price basis onto history (#710 / F21-A) against real PostgreSQL.
 *
 * <p>
 * The property that carries the whole feature is <b>"priced as of the event,
 * not as of now"</b>, so the fixture deliberately plants a later price change:
 * a backfill that looked at current prices would pick it up and fail.
 * </p>
 *
 * <p>
 * The second property is that "no price" must stay distinguishable from "free"
 * — an unpriced row keeps NULL prices and is marked UNAVAILABLE, never zero.
 * </p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Usage price backfill integration tests (PostgreSQL)")
class UsagePriceBackfillIntegrationTest {

    private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID PROVIDER = UUID.fromString("00000000-0000-0000-0000-0000000000e1");
    private static final UUID PRODUCT = UUID.fromString("00000000-0000-0000-0000-0000000000e2");
    private static final String MODEL = "backfill-model";
    /** The model name a Gemini request carries in its URL path (ADR-0030 D4). */
    private static final String GEMINI_MODEL = "gemini-2.5-pro";
    private static final String OTHER_MODEL = "backfill-unpriced-model";
    private static final String ZERO_TOKEN_MODEL = "backfill-zero-token-model";

    /**
     * Bulk rows for the scan test, kept apart so per-model lookups stay single-row.
     */
    private static final String SCAN_MODEL = "backfill-scan-model";

    /** Event happened two hours ago. */
    private static final Instant EVENT_AT = Instant.now().minusSeconds(2 * 3600);
    /** Price in force at the event: three hours ago. */
    private static final Instant PRICE_BEFORE_EVENT = Instant.now().minusSeconds(3 * 3600);
    /** A price change *after* the event: one hour ago. Must not be picked up. */
    private static final Instant PRICE_AFTER_EVENT = Instant.now().minusSeconds(3600);

    static {
        AbstractControlPlaneIntegrationTest.POSTGRES.getJdbcUrl();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        AbstractControlPlaneIntegrationTest.configureProperties(registry);
        registry.add("miqrokey.bootstrap-secret-file", () -> BootstrapHelper.secretFile().toAbsolutePath().toString());
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    NamedParameterJdbcTemplate jdbc;
    @Autowired
    PriceSnapshotRepository priceSnapshotRepository;

    private Cookie sessionCookie;
    private Cookie csrfCookie;
    private String csrfToken;

    @BeforeEach
    void setUp() throws Exception {
        reset();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "bf_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        sessionCookie = cookie(boot, "MIQROKEY_SESSION");
        csrfCookie = cookie(boot, "MIQROKEY_CSRF");
        csrfToken = csrfCookie != null ? csrfCookie.getValue() : "";
        Map<?, ?> body = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(
                        new PasswordChangeRequest((String) body.get("temporaryPassword"), "NewSecurePass1!"))))
                .andExpect(status().isOk());

        jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version)
                VALUES (:id, 'backfill-provider', 'Backfill Provider', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", PROVIDER));
        jdbc.update("""
                INSERT INTO provider_products
                    (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                     supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                VALUES (:id, :providerId, 'backfill-product', 'Backfill Product', 'PAYG', 'SINGLE_SHARED',
                        '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
                """, new MapSqlParameterSource("id", PRODUCT).addValue("providerId", PROVIDER));
    }

    @Test
    @DisplayName("prices as of the event, not as of now — a later price change must not leak in")
    void pricesAsOfTheEventNotNow() throws Exception {
        seedEvent(MODEL, EVENT_AT);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");
        // The decoy: cheaper/dearer prices that only became effective after the event.
        priceAllDimensions(MODEL, PRICE_AFTER_EVENT, "9.99", "9.99", "9.99", "9.99");

        Map<String, Object> result = backfill();
        assertThat(result.get("scanned")).isEqualTo(1);
        assertThat(result.get("complete")).isEqualTo(1);
        assertThat(result.get("unavailable")).isEqualTo(0);

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_input")).isEqualTo(new BigDecimal("1.0000000000"));
        assertThat(row.get("price_output")).isEqualTo(new BigDecimal("4.0000000000"));
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        assertThat(row.get("price_effective_from")).isNotNull();
    }

    @Test
    @DisplayName("the backfill's verdict matches the repository's as-of lookup for the same row")
    void agreesWithTheRepositoryLookup() throws Exception {
        seedEvent(MODEL, EVENT_AT);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");

        backfill();

        // The tie-break rule is written in two places (repository + backfill SQL); this
        // is
        // what keeps them honest, rather than a comment asking future readers to be
        // careful.
        BigDecimal fromRepository = priceSnapshotRepository.findLatestAt(PRODUCT, MODEL, PriceDimension.INPUT, EVENT_AT)
                .map(p -> p.unitPrice()).orElseThrow();
        assertThat(priceColumnsOf(MODEL).get("price_input")).isEqualTo(fromRepository);
    }

    @Test
    @DisplayName("the batch statement fetches per-call wildcard prices and the stamp freezes them")
    void selectBatchFetchesAndStampsPerCallWildcardPrices() throws Exception {
        // A tool-only event: no token dimensions participate, so the per-call prices
        // alone decide the verdict and the amount.
        seedEventWithToolCounts(MODEL, EVENT_AT, null, null, 2L, 3L, 5L);
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_BEFORE_EVENT, "0.03");
        priceWildcardPerCall("WEB_FETCH_CALL", PRICE_BEFORE_EVENT, "0.07");
        // Effective only after the event: the as-of rule must not pick it up.
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_AFTER_EVENT, "9.99");

        // Execute the production statement itself: the wildcard join and the as-of
        // rule are only visible in its output.
        Map<String, Object> selected = jdbc.queryForMap(selectBatchSql(),
                new MapSqlParameterSource("tenantId", TENANT)
                        .addValue("from", java.sql.Timestamp.from(EVENT_AT.minusSeconds(3600)))
                        .addValue("to", java.sql.Timestamp.from(EVENT_AT.plusSeconds(3600))).addValue("limit", 500));

        assertThat((BigDecimal) selected.get("price_web_search_call")).as("wildcard row as of the event")
                .isEqualByComparingTo("0.03");
        assertThat((BigDecimal) selected.get("price_web_fetch_call")).isEqualByComparingTo("0.07");

        // Fetching is now also writing: both per-call prices are frozen on the row.
        backfill();
        Map<String, Object> stamped = priceColumnsOf(MODEL);
        assertThat(stamped.get("price_web_search_call")).isEqualTo(new BigDecimal("0.0300000000"));
        assertThat(stamped.get("price_web_fetch_call")).isEqualTo(new BigDecimal("0.0700000000"));
        assertThat(stamped.get("price_currency")).isEqualTo("CNY");
        assertThat(stamped.get("price_status")).isEqualTo("COMPLETE");
        // 2 x 0.03 + 3 x 0.07 = 0.27, NOT divided by a million.
        assertThat(stamped.get("base_cost_amount")).isEqualTo(new BigDecimal("0.2700000000"));
    }

    @Test
    @DisplayName("an unpriced row is UNAVAILABLE with NULL prices — never a zero price")
    void unpricedRowStaysUnavailableAndIsNotZero() throws Exception {
        seedEvent(OTHER_MODEL, EVENT_AT);

        Map<String, Object> result = backfill();
        assertThat(result.get("unavailable")).isEqualTo(1);
        assertThat(result.get("complete")).isEqualTo(0);

        Map<String, Object> row = priceColumnsOf(OTHER_MODEL);
        assertThat(row.get("price_status")).isEqualTo("UNAVAILABLE");
        // "price unknown" must not be recorded as "free".
        assertThat(row.get("price_input")).isNull();
        assertThat(row.get("price_output")).isNull();
        assertThat(row.get("price_effective_from")).isNull();
    }

    @Test
    @DisplayName("only some dimensions priced yields PARTIAL, and the missing ones stay NULL")
    void partiallyPricedRowIsPartial() throws Exception {
        seedEvent(MODEL, EVENT_AT);
        price(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00");

        Map<String, Object> result = backfill();
        assertThat(result.get("partial")).isEqualTo(1);

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).isEqualTo("PARTIAL");
        assertThat(row.get("price_input")).isEqualTo(new BigDecimal("1.0000000000"));
        assertThat(row.get("price_output")).isNull();
    }

    @Test
    @DisplayName("re-running is a no-op: already-decided rows are never re-evaluated")
    void secondRunDoesNothing() throws Exception {
        seedEvent(OTHER_MODEL, EVENT_AT);

        assertThat(backfill().get("scanned")).isEqualTo(1);
        // Not even the UNAVAILABLE row is revisited — re-running must not be able to
        // revise a decision that was already made.
        assertThat(backfill().get("scanned")).isEqualTo(0);
    }

    @Test
    @DisplayName("a price that becomes effective later does not retroactively price an event")
    void pricePublishedAfterTheEventDoesNotApply() throws Exception {
        seedEvent(MODEL, EVENT_AT);
        // The event happened before any price existed.
        priceAllDimensions(MODEL, PRICE_AFTER_EVENT, "1.00", "4.00", "0.10", "0.20");

        backfill();

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).isEqualTo("UNAVAILABLE");
        assertThat(row.get("price_input")).isNull();
    }

    @Test
    @DisplayName("the base cost is frozen, and an unpriced event stays NULL rather than becoming 0")
    void baseCostIsFrozenAndNeverFaked() throws Exception {
        seedEvent(MODEL, EVENT_AT);
        seedEvent(OTHER_MODEL, EVENT_AT);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");

        backfill();

        // (1000 x 1.00 + 500 x 4.00) / 1e6
        assertThat(priceColumnsOf(MODEL).get("base_cost_amount")).isEqualTo(new BigDecimal("0.0030000000"));
        // The unpriced event must NOT be recorded as free: NULL is the fact "we could
        // not price
        // this", and a 0 here would be indistinguishable from a genuine zero price.
        assertThat(priceColumnsOf(OTHER_MODEL).get("base_cost_amount")).isNull();
    }

    @Test
    @DisplayName("a dimension the event never used does not make it partial")
    void unusedDimensionDoesNotMakeRowPartial() throws Exception {
        // The shape every event has on a catalogue that simply has no cache_creation
        // price:
        // input/output priced, and no cache tokens at all. Judging by price
        // availability alone
        // called this PARTIAL — and flagged a dimension that never took part in the
        // sum.
        seedEvent(MODEL, EVENT_AT);
        price(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00");
        price(MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00");

        backfill();

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        // And the base cost covers both priced dimensions.
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("0.0030000000"));
    }

    @Test
    @DisplayName("a dimension the event DID use, but has no price, makes it partial")
    void usedButUnpricedDimensionMakesRowPartial() throws Exception {
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, output_tokens, cache_creation_input_tokens,
                    is_complete, usage_missing, occurred_at)
                VALUES (:id, :tenantId, :keyId, :projectId, :productId, :modelId,
                    'gw-cache-create', 1000, 500, 200, TRUE, FALSE, :occurredAt)
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", TENANT)
                        .addValue("keyId", UUID.randomUUID()).addValue("projectId", UUID.randomUUID())
                        .addValue("productId", PRODUCT).addValue("modelId", MODEL)
                        .addValue("occurredAt", java.sql.Timestamp.from(EVENT_AT)));
        price(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00");
        price(MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00");

        backfill();

        // cache_creation tokens exist and have no price, so this one really is short.
        assertThat(priceColumnsOf(MODEL).get("price_status")).isEqualTo("PARTIAL");
    }

    /**
     * Gemini's {@code usageMetadata} has no cache-creation counter, and the
     * observer normalises the missing dimension to an explicit 0 (ADR-0030 D6). An
     * explicit zero means "this dimension was not used", not "its price is
     * unknown": the row must be COMPLETE with input/output/cache-read prices alone.
     * The opposite — treating 0 as a participating dimension with no price — would
     * mark every Gemini row PARTIAL.
     *
     * <p>
     * The same row also pins the thinking accounting: the observer folds
     * {@code thoughtsTokenCount} into {@code output_tokens} (Google bills it at the
     * output rate and reports it outside {@code candidatesTokenCount}), and stores
     * the same count in {@code reasoning_tokens} as an observation. Pricing must
     * multiply the 55 output tokens once; counting reasoning again would yield
     * 0.000353 instead of 0.000293.
     * </p>
     */
    @Test
    @DisplayName("Gemini row: cache_creation=0 is not a missing price, and thinking is priced once inside output")
    void geminiZeroCacheCreationIsCompleteAndThinkingIsPricedOnce() throws Exception {
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, output_tokens, cache_read_input_tokens,
                    cache_creation_input_tokens, reasoning_tokens, total_tokens,
                    is_complete, usage_missing, occurred_at)
                VALUES (:id, :tenantId, :keyId, :projectId, :productId, :modelId,
                    'gw-gemini-pricing', 70, 55, 30, 0, 15, 160, TRUE, FALSE, :occurredAt)
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", TENANT)
                        .addValue("keyId", UUID.randomUUID()).addValue("projectId", UUID.randomUUID())
                        .addValue("productId", PRODUCT).addValue("modelId", GEMINI_MODEL)
                        .addValue("occurredAt", java.sql.Timestamp.from(EVENT_AT)));
        // Exactly the dimensions Gemini can bill: no CACHE_CREATION price row on
        // purpose, because Gemini has no cache-write dimension.
        price(GEMINI_MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00");
        price(GEMINI_MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00");
        price(GEMINI_MODEL, "CACHE_READ", PRICE_BEFORE_EVENT, "0.10");

        Map<String, Object> result = backfill();
        assertThat(result.get("complete")).isEqualTo(1);
        assertThat(result.get("partial")).isEqualTo(0);

        Map<String, Object> row = priceColumnsOf(GEMINI_MODEL);
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        assertThat(row.get("price_cache_creation"))
                .as("the unused dimension stays unpriced, and does not block COMPLETE").isNull();
        // (70 x 1.00 + 55 x 4.00 + 30 x 0.10) / 1e6. Output already includes the 15
        // thinking tokens; adding reasoning_tokens again would make it 0.000353.
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("0.0002930000"));
    }

    /**
     * The price basis is looked up by the row's own {@code model_id} — for Gemini
     * that is the model parsed from the URL path (ADR-0030 D4). A price row for a
     * sibling model must not leak across, which is what a product-wide lookup would
     * do.
     */
    @Test
    @DisplayName("price lookup is scoped to the row's model id: a sibling model's price never applies")
    void priceLookupIsScopedToTheRowsModelId() throws Exception {
        seedEvent(GEMINI_MODEL, EVENT_AT);
        price(OTHER_MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00");
        price(OTHER_MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00");

        Map<String, Object> result = backfill();
        assertThat(result.get("unavailable")).isEqualTo(1);

        Map<String, Object> row = priceColumnsOf(GEMINI_MODEL);
        assertThat(row.get("price_status")).isEqualTo("UNAVAILABLE");
        assertThat(row.get("price_input")).isNull();
    }

    // -------------------------------------------------------------------
    // ADR-0028 D5/D6/D8: per-call usage, unknown kinds, units and currency

    @Test
    @DisplayName("per-call usage with no price keeps the row off COMPLETE")
    void perCallUsageWithoutPriceIsNotComplete() throws Exception {
        seedEventWithToolCalls(MODEL, EVENT_AT, 2L, 3L);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");

        Map<String, Object> result = backfill();
        assertThat(result.get("partial")).isEqualTo(1);

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).as("unknown per-call usage is not free").isEqualTo("PARTIAL");
        assertThat(row.get("price_web_search_call")).isNull();
        assertThat(row.get("price_web_fetch_call")).isNull();
        // The known token part is still frozen; the gap is the per-call part.
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("0.0030000000"));
    }

    @Test
    @DisplayName("per-call cost is money as it stands — never divided by a million")
    void perCallCostIsNotDividedByAMillion() throws Exception {
        seedEventWithToolCounts(MODEL, EVENT_AT, null, null, 3L, null, 3L);
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_BEFORE_EVENT, "2.00");

        Map<String, Object> result = backfill();
        assertThat(result.get("complete")).isEqualTo(1);

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        // 3 calls x 2.00 = 6.00 — not 0.000006.
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("6.0000000000"));
    }

    @Test
    @DisplayName("a 0 per-call price is explicit free: COMPLETE with a frozen 0, never NULL")
    void zeroPerCallPriceIsExplicitFree() throws Exception {
        seedEventWithToolCounts(MODEL, EVENT_AT, null, null, 2L, null, 2L);
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_BEFORE_EVENT, "0");

        Map<String, Object> result = backfill();
        assertThat(result.get("complete")).isEqualTo(1);
        assertThat(result.get("unavailable")).isEqualTo(0);

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_web_search_call")).as("0 is a priced fact, not an absent one").isNotNull();
        assertThat((BigDecimal) row.get("price_web_search_call")).isEqualByComparingTo("0");
        assertThat(row.get("price_status")).as("an explicitly free dimension is fully priced").isEqualTo("COMPLETE");
        assertThat(row.get("base_cost_amount")).as("explicit free is a 0 amount, not NULL").isNotNull();
        assertThat((BigDecimal) row.get("base_cost_amount")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("no per-call price row stays unpriced: not COMPLETE, and the amount stays NULL")
    void absentPerCallPriceIsNotZero() throws Exception {
        // The same event shape as the explicit-free case, minus the price row. The
        // only priced-dimension candidate is the unpriced web search, so classify
        // has nothing to price: UNAVAILABLE, with NULL — not the 0 above.
        seedEventWithToolCounts(MODEL, EVENT_AT, null, null, 2L, null, 2L);

        Map<String, Object> result = backfill();
        assertThat(result.get("unavailable")).isEqualTo(1);

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_web_search_call")).isNull();
        assertThat(row.get("price_status")).as("missing price is not free").isEqualTo("UNAVAILABLE");
        assertThat(row.get("base_cost_amount")).isNull();
    }

    @Test
    @DisplayName("0 vs no price: COMPLETE vs PARTIAL on a row that also carries priced tokens")
    void zeroAndMissingPerCallPriceDifferOnTheSameTokenRowShape() throws Exception {
        // Identical token usage and token prices; the only difference is whether the
        // product-level 0 per-call row was already in force. The wildcard applies to
        // every model, so the "missing" event is placed before that row's
        // effective_from instead of on a second product.
        Instant tokenPriceFrom = PRICE_BEFORE_EVENT.minusSeconds(3600);
        seedEventWithToolCounts(MODEL, EVENT_AT, 1000L, 500L, 2L, null, 2L);
        seedEventWithToolCounts(OTHER_MODEL, tokenPriceFrom, 1000L, 500L, 2L, null, 2L);
        priceAllDimensions(MODEL, tokenPriceFrom, "1.00", "4.00", "0.10", "0.20");
        priceAllDimensions(OTHER_MODEL, tokenPriceFrom, "1.00", "4.00", "0.10", "0.20");
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_BEFORE_EVENT, "0");

        backfill();

        Map<String, Object> explicitFree = priceColumnsOf(MODEL);
        assertThat(explicitFree.get("price_status")).isEqualTo("COMPLETE");
        assertThat((BigDecimal) explicitFree.get("price_web_search_call")).isEqualByComparingTo("0");
        // (1000 x 1.00 + 500 x 4.00) / 1e6 + 2 x 0 = 0.003.
        assertThat((BigDecimal) explicitFree.get("base_cost_amount")).isEqualByComparingTo("0.003");

        Map<String, Object> missingPrice = priceColumnsOf(OTHER_MODEL);
        assertThat(missingPrice.get("price_status")).as("the unpriced tool dimension keeps it off COMPLETE")
                .isEqualTo("PARTIAL");
        assertThat(missingPrice.get("price_web_search_call")).isNull();
        // The priced token part is still frozen; only the tool part is unknown.
        assertThat((BigDecimal) missingPrice.get("base_cost_amount")).isEqualByComparingTo("0.003");
    }

    @Test
    @DisplayName("unknown tool kinds are witnessed and never allow COMPLETE")
    void unknownToolKindsPreventComplete() throws Exception {
        // 4 tool calls in total, only 1 named: the other 3 are kinds this build does
        // not know. Every known dimension is priced, so only the residual stands in
        // the way of COMPLETE.
        seedEventWithToolCounts(MODEL, EVENT_AT, 1000L, 500L, 1L, null, 4L);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_BEFORE_EVENT, "0.03");

        backfill();

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).as("3 unknown calls cannot be priced by construction").isEqualTo("PARTIAL");
        assertThat(row.get("price_web_search_call")).isEqualTo(new BigDecimal("0.0300000000"));
        // The known part still includes the priced web search: 0.003 + 1 x 0.03.
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("0.0330000000"));
    }

    @Test
    @DisplayName("a missing tool total is not a completeness witness")
    void nullToolTotalDoesNotInventAResidual() throws Exception {
        // server_tool_calls is NULL ("not reported"), so absent split counters must
        // not manufacture unknown calls. All token dimensions are priced.
        seedEvent(MODEL, EVENT_AT);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");

        backfill();

        assertThat(priceColumnsOf(MODEL).get("price_status")).isEqualTo("COMPLETE");
    }

    @Test
    @DisplayName("mixed currencies are UNAVAILABLE and write no price basis")
    void mixedCurrencyIsUnavailableAndWritesNoPrices() throws Exception {
        seedEvent(MODEL, EVENT_AT);
        price(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00", "CNY");
        price(MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00", "USD");

        Map<String, Object> result = backfill();
        assertThat(result.get("unavailable")).isEqualTo(1);
        assertThat(result.get("mixedCurrency")).isEqualTo(1);

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).isEqualTo("UNAVAILABLE");
        assertThat(row.get("price_input")).isNull();
        assertThat(row.get("price_output")).isNull();
        assertThat(row.get("price_cache_read")).isNull();
        assertThat(row.get("price_cache_creation")).isNull();
        assertThat(row.get("price_web_search_call")).isNull();
        assertThat(row.get("price_web_fetch_call")).isNull();
        assertThat(row.get("price_currency")).as("no single currency can be written").isNull();
        assertThat(row.get("base_cost_amount")).as("no basis, no amount").isNull();
    }

    @Test
    @DisplayName("an unused dimension's currency does not contaminate the price basis")
    void unusedDimensionsCurrencyIsNotPartOfTheBasis() throws Exception {
        // Only OUTPUT tokens participate; the INPUT price row is in another currency
        // but priced nothing for this event, so the basis is still USD.
        seedEventWithToolCounts(MODEL, EVENT_AT, null, 500L, null, null, null);
        price(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00", "CNY");
        price(MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00", "USD");

        backfill();

        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        assertThat(row.get("price_currency")).isEqualTo("USD");
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("0.0020000000"));
    }

    @Test
    @DisplayName("re-running never rewrites frozen per-call prices or their amount")
    void stampedPerCallBasisIsNeverRewritten() throws Exception {
        seedEventWithToolCounts(MODEL, EVENT_AT, 1000L, 500L, 3L, 1L, 4L);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_BEFORE_EVENT, "2.00");
        priceWildcardPerCall("WEB_FETCH_CALL", PRICE_BEFORE_EVENT, "5.00");

        backfill();
        Map<String, Object> first = priceColumnsOf(MODEL);
        // 0.003 token + 3 x 2.00 + 1 x 5.00 = 11.003.
        assertThat(first.get("base_cost_amount")).isEqualTo(new BigDecimal("11.0030000000"));

        // A later, much cheaper catalogue row must not move a stamped decision.
        priceWildcardPerCall("WEB_SEARCH_CALL", PRICE_AFTER_EVENT, "0.01");
        Map<String, Object> second = backfill();
        assertThat(second.get("scanned")).isEqualTo(0);
        assertThat(second.get("reclassified")).isEqualTo(0);

        Map<String, Object> after = priceColumnsOf(MODEL);
        assertThat(after.get("price_web_search_call")).isEqualTo(new BigDecimal("2.0000000000"));
        assertThat(after.get("price_web_fetch_call")).isEqualTo(new BigDecimal("5.0000000000"));
        assertThat(after.get("base_cost_amount")).isEqualTo(new BigDecimal("11.0030000000"));
        assertThat(after.get("price_status")).isEqualTo("COMPLETE");
    }

    // -------------------------------------------------------------------
    // #771: rows stamped before base_cost_amount existed

    @Test
    @DisplayName("completes the base cost of rows stamped before the column existed (#771)")
    void completesBaseCostOfRowsStampedBeforeTheColumnExisted() throws Exception {
        seedStampedEvent(MODEL, "COMPLETE", 1000L, 500L, "1.00", "4.00");

        Map<String, Object> result = backfill();

        // Nothing was re-evaluated — there was no decision left to make, only an
        // amount left to write.
        assertThat(result.get("scanned")).isEqualTo(0);
        assertThat(result.get("baseCostFilled")).isEqualTo(1);
        Map<String, Object> row = priceColumnsOf(MODEL);
        // (1000 x 1.00 + 500 x 4.00) / 1e6
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("0.0030000000"));
        // Completing the record must not revise it.
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        assertThat(row.get("price_input")).isEqualTo(new BigDecimal("1.0000000000"));
    }

    @Test
    @DisplayName("the completion derives from the row's frozen prices, not from the catalogue")
    void completionDerivesFromFrozenPricesNotTheCatalogue() throws Exception {
        seedStampedEvent(MODEL, "COMPLETE", 1000L, 500L, "1.00", "4.00");
        // Published only now: re-deriving from the catalogue would pick this up and
        // silently inflate an amount whose whole point is to be frozen.
        priceAllDimensions(MODEL, PRICE_AFTER_EVENT, "9.99", "9.99", "9.99", "9.99");

        backfill();

        assertThat(priceColumnsOf(MODEL).get("base_cost_amount")).isEqualTo(new BigDecimal("0.0030000000"));
    }

    @Test
    @DisplayName("rows that cannot be priced keep NULL — the completion never invents a zero")
    void completionLeavesUnpriceableRowsNull() throws Exception {
        // UNAVAILABLE: its NULL records that no price was in force.
        seedStampedEvent(OTHER_MODEL, "UNAVAILABLE", 1000L, 500L, null, null);
        // COMPLETE with no tokens at all: nothing to sum, so nothing derivable — and
        // it must not be re-selected for ever.
        seedStampedEvent(ZERO_TOKEN_MODEL, "COMPLETE", null, null, null, null);

        Map<String, Object> result = backfill();

        assertThat(result.get("baseCostFilled")).isEqualTo(0);
        assertThat(priceColumnsOf(OTHER_MODEL).get("base_cost_amount")).isNull();
        assertThat(priceColumnsOf(ZERO_TOKEN_MODEL).get("base_cost_amount")).isNull();
    }

    @Test
    @DisplayName("the completion is idempotent: a second pass has nothing left to do")
    void completionIsIdempotent() throws Exception {
        seedStampedEvent(MODEL, "COMPLETE", 1000L, 500L, "1.00", "4.00");

        assertThat(backfill().get("baseCostFilled")).isEqualTo(1);
        assertThat(backfill().get("baseCostFilled")).isEqualTo(0);
    }

    // -------------------------------------------------------------------
    // #777: verdicts left behind by a rule that has since moved

    @Test
    @DisplayName("a verdict the current rule disagrees with is recomputed (#777)")
    void staleVerdictIsRecomputed() throws Exception {
        // PARTIAL was stamped by a rule that asked whether a price existed for a
        // dimension, not whether the event used it. This event carries no cache tokens
        // at all, so under the rule in force today it is COMPLETE.
        seedStampedEvent(MODEL, "PARTIAL", 1000L, 500L, "1.00", "4.00");

        Map<String, Object> result = backfill();

        assertThat(result.get("scanned")).isEqualTo(0);
        assertThat(result.get("reclassified")).isEqualTo(1);
        Map<String, Object> row = priceColumnsOf(MODEL);
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        // Only the verdict moves: the frozen basis and the amount are facts.
        assertThat(row.get("price_input")).isEqualTo(new BigDecimal("1.0000000000"));
        assertThat(row.get("base_cost_amount")).isEqualTo(new BigDecimal("0.0030000000"));
    }

    @Test
    @DisplayName("recomputing is idempotent: a second pass changes nothing")
    void reclassifyIsIdempotent() throws Exception {
        seedStampedEvent(MODEL, "PARTIAL", 1000L, 500L, "1.00", "4.00");

        assertThat(backfill().get("reclassified")).isEqualTo(1);
        assertThat(backfill().get("reclassified")).isEqualTo(0);
    }

    @Test
    @DisplayName("a row with no tokens at all becomes COMPLETE, and still gets no invented amount")
    void zeroTokenRowBecomesCompleteWithoutAnAmount() throws Exception {
        seedStampedEvent(OTHER_MODEL, "UNAVAILABLE", null, null, null, null);

        backfill();

        Map<String, Object> row = priceColumnsOf(OTHER_MODEL);
        // No dimension took part in any calculation, so the row is trivially priced —
        // and the amount stays NULL, because there is nothing to sum. That is the same
        // NULL a summary reads for it, so the two agree.
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        assertThat(row.get("base_cost_amount")).isNull();
    }

    @Test
    @DisplayName("the scan reaches past a full batch of rows the rule already agrees with")
    void scanDoesNotStopAtAFullBatchOfCorrectRows() throws Exception {
        // A full batch (500+) of rows the current rule is happy with, laid down
        // first...
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, output_tokens, is_complete, usage_missing, occurred_at,
                    price_input, price_output, price_currency, price_source, price_status)
                SELECT gen_random_uuid(), :tenantId, :keyId, :projectId, :productId, :modelId,
                    'gw-scan-' || g, 1000, 500, TRUE, FALSE, :occurredAt, 1.00, 4.00, 'CNY', 'MANUAL', 'COMPLETE'
                  FROM generate_series(1, 501) g
                """,
                new MapSqlParameterSource("tenantId", TENANT).addValue("keyId", UUID.randomUUID())
                        .addValue("projectId", UUID.randomUUID()).addValue("productId", PRODUCT)
                        .addValue("modelId", SCAN_MODEL).addValue("occurredAt", java.sql.Timestamp.from(EVENT_AT)));

        // ...and one stale row behind them. A pass that re-queried "the rows that need
        // work" would take a full page of already-correct rows, change nothing, and
        // stop — leaving this one stranded for good. The keyset scan walks past them.
        seedStampedEventAt(MODEL, "PARTIAL", 1000L, 500L, "1.00", "4.00", EVENT_AT.plusSeconds(60));

        Map<String, Object> result = backfill();

        assertThat(result.get("reclassified")).isEqualTo(1);
        assertThat(priceColumnsOf(MODEL).get("price_status")).isEqualTo("COMPLETE");
    }

    // -------------------------------------------------------------------
    // #1498: tiered prices pick the band the cumulative volume falls in

    @Test
    @DisplayName("#1498: a volume inside the first band is priced by the first band")
    void volumeInFirstBandUsesFirstBand() throws Exception {
        // 400 + 500 = 900 input tokens by the time this event is priced; the first
        // band [0, 1000) covers it.
        seedEventWithInputTokens(MODEL, EVENT_AT.minusSeconds(120), 400L);
        seedEventWithInputTokens(MODEL, EVENT_AT, 500L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00", 0L, 1_000L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "5.00", 1_000L, null);
        price(MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00");

        backfill();

        Map<String, Object> row = priceColumnsOfAt(MODEL, EVENT_AT);
        assertThat(row.get("price_input")).as("900 tokens sits in [0, 1000)").isEqualTo(new BigDecimal("1.0000000000"));
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
    }

    @Test
    @DisplayName("#1498: a volume past the first band is priced by the second band")
    void volumeInSecondBandUsesSecondBand() throws Exception {
        // 900 tokens before, plus this event's 500 → 1400, in [1000, ∞).
        seedEventWithInputTokens(MODEL, EVENT_AT.minusSeconds(120), 900L);
        seedEventWithInputTokens(MODEL, EVENT_AT, 500L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00", 0L, 1_000L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "5.00", 1_000L, null);
        price(MODEL, "OUTPUT", PRICE_BEFORE_EVENT, "4.00");

        backfill();

        Map<String, Object> row = priceColumnsOfAt(MODEL, EVENT_AT);
        assertThat(row.get("price_input")).as("1400 tokens sits in [1000, ∞)")
                .isEqualTo(new BigDecimal("5.0000000000"));
    }

    @Test
    @DisplayName("#1498: a volume no band covers is UNAVAILABLE with NULL prices, not the nearest band")
    void uncoveredVolumeIsUnavailableAndNotTheNearestBand() throws Exception {
        // Only [0, 1000) is defined; 1500 tokens is past it. The row must not borrow
        // the first band's price — that is the silent wrong number V79 exists to
        // remove.
        seedEventWithInputTokens(MODEL, EVENT_AT, 1_500L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00", 0L, 1_000L);

        Map<String, Object> result = backfill();

        assertThat(result.get("unavailable")).isEqualTo(1);
        Map<String, Object> row = priceColumnsOfAt(MODEL, EVENT_AT);
        assertThat(row.get("price_status")).isEqualTo("UNAVAILABLE");
        assertThat(row.get("price_input")).isNull();
        assertThat(row.get("base_cost_amount")).isNull();
    }

    @Test
    @DisplayName("#1498 regression: a flat price still prices every volume, exactly as before")
    void flatPriceStillPricesEveryVolume() throws Exception {
        seedEventWithInputTokens(MODEL, EVENT_AT, 2_000_000L);
        priceAllDimensions(MODEL, PRICE_BEFORE_EVENT, "1.00", "4.00", "0.10", "0.20");

        backfill();

        Map<String, Object> row = priceColumnsOfAt(MODEL, EVENT_AT);
        assertThat(row.get("price_status")).isEqualTo("COMPLETE");
        assertThat(row.get("price_input")).isEqualTo(new BigDecimal("1.0000000000"));
    }

    @Test
    @DisplayName("#1498: cumulative volume counts already-stamped rows in the window")
    void cumulativeVolumeCountsAlreadyStampedRows() throws Exception {
        // The early row is already priced (that is what a previous run leaves
        // behind); its 900 tokens are still part of the volume the provider metered,
        // so the later 500-token row must land in the second band.
        seedStampedEventAt(MODEL, "COMPLETE", 900L, null, "1.00", null, EVENT_AT.minusSeconds(120));
        seedEventWithInputTokens(MODEL, EVENT_AT, 500L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00", 0L, 1_000L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "5.00", 1_000L, null);

        backfill();

        assertThat(priceColumnsOfAt(MODEL, EVENT_AT).get("price_input")).isEqualTo(new BigDecimal("5.0000000000"));
    }

    @Test
    @DisplayName("#1498: the band boundary is inclusive at its lower bound")
    void bandBoundaryIsInclusiveAtItsLowerBound() throws Exception {
        // 1000 before + 200 now = 1200 lands in [1000, ∞); the row that itself
        // brings the total to exactly 1000 belongs to [1000, ∞) too — left-closed.
        seedEventWithInputTokens(MODEL, EVENT_AT.minusSeconds(120), 800L);
        seedEventWithInputTokens(MODEL, EVENT_AT, 200L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "1.00", 0L, 1_000L);
        priceBand(MODEL, "INPUT", PRICE_BEFORE_EVENT, "5.00", 1_000L, null);

        backfill();

        assertThat(priceColumnsOfAt(MODEL, EVENT_AT).get("price_input")).as("1000 is inside [1000, ∞)")
                .isEqualTo(new BigDecimal("5.0000000000"));
        assertThat(priceColumnsOfAt(MODEL, EVENT_AT.minusSeconds(120)).get("price_input")).as("800 is inside [0, 1000)")
                .isEqualTo(new BigDecimal("1.0000000000"));
    }

    // -------------------------------------------------------------------

    private Map<String, Object> backfill() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/admin/usage-price-backfill")
                .param("from", Instant.now().minusSeconds(86400).toString()).param("to", Instant.now().toString())
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)).andExpect(status().isOk())
                .andReturn();
        return objectMapper.readValue(res.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class);
    }

    private void seedEvent(String model, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, output_tokens, is_complete, usage_missing, occurred_at)
                VALUES (:id, :tenantId, :keyId, :projectId, :productId, :modelId,
                    :requestId, 1000, 500, TRUE, FALSE, :occurredAt)
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", TENANT)
                        .addValue("keyId", UUID.randomUUID()).addValue("projectId", UUID.randomUUID())
                        .addValue("productId", PRODUCT).addValue("modelId", model).addValue("requestId", "gw-" + model)
                        .addValue("occurredAt", java.sql.Timestamp.from(occurredAt)));
    }

    private void priceAllDimensions(String model, Instant effectiveFrom, String input, String output, String cacheRead,
            String cacheCreation) {
        price(model, "INPUT", effectiveFrom, input);
        price(model, "OUTPUT", effectiveFrom, output);
        price(model, "CACHE_READ", effectiveFrom, cacheRead);
        price(model, "CACHE_CREATION", effectiveFrom, cacheCreation);
    }

    private void price(String model, String priceDimension, Instant effectiveFrom, String unitPrice) {
        price(model, priceDimension, effectiveFrom, unitPrice, "CNY");
    }

    private void price(String model, String dimension, Instant effectiveFrom, String unitPrice, String currency) {
        jdbc.update("""
                INSERT INTO price_snapshot
                    (id, provider_product_id, model_id, price_dimension, currency, unit_price, effective_from, source)
                VALUES (:id, :productId, :modelId, :dimension, :currency, :unitPrice, :effectiveFrom, 'MANUAL')
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", PRODUCT)
                        .addValue("modelId", model).addValue("dimension", dimension).addValue("currency", currency)
                        .addValue("unitPrice", new BigDecimal(unitPrice))
                        .addValue("effectiveFrom", java.sql.Timestamp.from(effectiveFrom)));
    }

    /**
     * A tiered price row: {@code [from, to)}, with a null {@code to} open-ended
     * (#1498).
     */
    private void priceBand(String model, String priceDimension, Instant effectiveFrom, String unitPrice, Long tierFrom,
            Long tierTo) {
        jdbc.update("""
                INSERT INTO price_snapshot
                    (id, provider_product_id, model_id, price_dimension, currency, unit_price, effective_from, source,
                     tier_from_tokens, tier_to_tokens)
                VALUES (:id, :productId, :modelId, :priceDimension, 'CNY', :unitPrice, :effectiveFrom, 'MANUAL',
                        :tierFrom, :tierTo)
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", PRODUCT)
                        .addValue("modelId", model).addValue("priceDimension", priceDimension)
                        .addValue("unitPrice", new BigDecimal(unitPrice))
                        .addValue("effectiveFrom", java.sql.Timestamp.from(effectiveFrom))
                        .addValue("tierFrom", tierFrom).addValue("tierTo", tierTo));
    }

    /**
     * A product-level per-call row — wildcard model, {@code PER_CALL}, flat, manual
     * — the only shape V83 allows for {@code WEB_SEARCH_CALL} /
     * {@code WEB_FETCH_CALL}.
     */
    private void priceWildcardPerCall(String dimension, Instant effectiveFrom, String unitPrice) {
        priceWildcardPerCall(dimension, effectiveFrom, unitPrice, "CNY");
    }

    private void priceWildcardPerCall(String dimension, Instant effectiveFrom, String unitPrice, String currency) {
        jdbc.update("""
                INSERT INTO price_snapshot
                    (id, provider_product_id, model_id, price_dimension, price_unit, currency, unit_price,
                     effective_from, source)
                VALUES (:id, :productId, '*', :dimension, 'PER_CALL', :currency, :unitPrice, :effectiveFrom, 'MANUAL')
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", PRODUCT)
                        .addValue("dimension", dimension).addValue("currency", currency)
                        .addValue("unitPrice", new BigDecimal(unitPrice))
                        .addValue("effectiveFrom", java.sql.Timestamp.from(effectiveFrom)));
    }

    private void seedEventWithToolCalls(String model, Instant occurredAt, long webSearchCalls, long webFetchCalls) {
        seedEventWithToolCounts(model, occurredAt, 1000L, 500L, webSearchCalls, webFetchCalls, null);
    }

    /**
     * One event with explicit token and tool counters. Any argument may be null —
     * that is the "provider did not report it" fact, which is different from zero.
     */
    private void seedEventWithToolCounts(String model, Instant occurredAt, Long inputTokens, Long outputTokens,
            Long webSearchCalls, Long webFetchCalls, Long serverToolCalls) {
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, output_tokens, web_search_calls, web_fetch_calls,
                    server_tool_calls, is_complete, usage_missing, occurred_at)
                VALUES (:id, :tenantId, :keyId, :projectId, :productId, :modelId,
                    :requestId, :inputTokens, :outputTokens, :webSearchCalls, :webFetchCalls,
                    :serverToolCalls, TRUE, FALSE, :occurredAt)
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", TENANT)
                        .addValue("keyId", UUID.randomUUID()).addValue("projectId", UUID.randomUUID())
                        .addValue("productId", PRODUCT).addValue("modelId", model).addValue("requestId", "gw-" + model)
                        .addValue("inputTokens", inputTokens).addValue("outputTokens", outputTokens)
                        .addValue("webSearchCalls", webSearchCalls).addValue("webFetchCalls", webFetchCalls)
                        .addValue("serverToolCalls", serverToolCalls)
                        .addValue("occurredAt", java.sql.Timestamp.from(occurredAt)));
    }

    /**
     * The production batch statement. It is private because only {@link #backfill}
     * may run it; a test that needs to observe the fetched-but-not-written per-call
     * columns has to read it back rather than change production visibility.
     */
    private static String selectBatchSql() throws ReflectiveOperationException {
        Field field = UsagePriceBackfillService.class.getDeclaredField("SELECT_BATCH");
        field.setAccessible(true);
        return (String) field.get(null);
    }

    private void seedEventWithInputTokens(String model, Instant occurredAt, long inputTokens) {
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, is_complete, usage_missing, occurred_at)
                VALUES (:id, :tenantId, :keyId, :projectId, :productId, :modelId,
                    :requestId, :inputTokens, TRUE, FALSE, :occurredAt)
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", TENANT)
                .addValue("keyId", UUID.randomUUID()).addValue("projectId", UUID.randomUUID())
                .addValue("productId", PRODUCT).addValue("modelId", model)
                .addValue("requestId", "gw-" + model + "-" + occurredAt.toEpochMilli())
                .addValue("inputTokens", inputTokens).addValue("occurredAt", java.sql.Timestamp.from(occurredAt)));
    }

    /**
     * The one row for {@code model} at {@code occurredAt} — the tier tests seed
     * several events of the same model, so the single-row helper cannot apply.
     */
    private Map<String, Object> priceColumnsOfAt(String model, Instant occurredAt) {
        return jdbc.queryForMap("""
                SELECT price_input, price_output, price_cache_read, price_cache_creation,
                       price_web_search_call, price_web_fetch_call, price_currency, price_status,
                       price_effective_from, base_cost_amount
                  FROM usage_event
                 WHERE tenant_id = :tenantId AND model_id = :modelId AND occurred_at = :occurredAt
                """, new MapSqlParameterSource("tenantId", TENANT).addValue("modelId", model).addValue("occurredAt",
                java.sql.Timestamp.from(occurredAt)));
    }

    private Map<String, Object> priceColumnsOf(String model) {
        return jdbc.queryForMap("""
                SELECT price_input, price_output, price_cache_read, price_cache_creation,
                       price_web_search_call, price_web_fetch_call, price_currency, price_status,
                       price_effective_from, base_cost_amount
                  FROM usage_event WHERE tenant_id = :tenantId AND model_id = :modelId
                """, new MapSqlParameterSource("tenantId", TENANT).addValue("modelId", model));
    }

    /**
     * A row in the state #771 leaves behind: the price basis was frozen, but the
     * frozen <em>amount</em> is missing because the column did not exist yet.
     */
    private void seedStampedEvent(String model, String status, Long inputTokens, Long outputTokens, String priceInput,
            String priceOutput) {
        seedStampedEventAt(model, status, inputTokens, outputTokens, priceInput, priceOutput, EVENT_AT);
    }

    /**
     * As {@link #seedStampedEvent}, at a chosen instant — lets a test order the
     * scan.
     */
    private void seedStampedEventAt(String model, String status, Long inputTokens, Long outputTokens, String priceInput,
            String priceOutput, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, virtual_key_id, project_id, provider_product_id, model_id,
                    gateway_request_id, input_tokens, output_tokens, is_complete, usage_missing, occurred_at,
                    price_input, price_output, price_currency, price_effective_from, price_source, price_status)
                VALUES (:id, :tenantId, :keyId, :projectId, :productId, :modelId,
                    :requestId, :inputTokens, :outputTokens, TRUE, FALSE, :occurredAt,
                    :priceInput, :priceOutput, 'CNY', :occurredAt, 'MANUAL', :status)
                """,
                new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", TENANT)
                        .addValue("keyId", UUID.randomUUID()).addValue("projectId", UUID.randomUUID())
                        .addValue("productId", PRODUCT).addValue("modelId", model).addValue("requestId", "gw-" + model)
                        .addValue("inputTokens", inputTokens).addValue("outputTokens", outputTokens)
                        .addValue("occurredAt", java.sql.Timestamp.from(occurredAt))
                        .addValue("priceInput", priceInput == null ? null : new BigDecimal(priceInput))
                        .addValue("priceOutput", priceOutput == null ? null : new BigDecimal(priceOutput))
                        .addValue("status", status));
    }

    /**
     * Child-first. Six tables reference {@code provider_products} (V1 subscriptions
     * and grants, V5 cache entries and price rows, V7 model catalog, V57
     * unattributed policy); deleting the parent while any of them still holds a row
     * fails with a foreign-key violation. The previous list covered only two of the
     * six, which went unnoticed until another integration class left a subscription
     * behind in the shared container.
     */
    private void reset() {
        for (String table : List.of("usage_event", "cache_entry", "price_snapshot", "unattributed_policy",
                "model_catalog", "project_provider_grants", "upstream_credential_versions", "upstream_credentials",
                "plan_seats", "upstream_subscriptions", "provider_products", "providers", "admin_audit_events",
                "user_sessions", "users")) {
            jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
        }
    }

    private static Cookie cookie(MvcResult r, String name) {
        if (r.getResponse().getCookies() == null) {
            return null;
        }
        for (Cookie c : r.getResponse().getCookies()) {
            if (name.equals(c.getName())) {
                return c;
            }
        }
        return null;
    }
}
