package com.miqroera.miqrokey.controlplane.controller;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.LoginRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import com.miqroera.miqrokey.domain.service.PasswordHasher;
import jakarta.servlet.http.Cookie;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterEach;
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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.IntConsumer;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin-wide usage endpoints (G4.1) against real PostgreSQL: whole-tenant
 * aggregation with optional filters (user/project/key/credential/subscription/
 * vendor/model), paged records, and SYSTEM_ADMIN-only access.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Admin usage API integration tests (PostgreSQL)")
class AdminUsageApiIntegrationTest {

    static final String MODEL = "claude-3-7-sonnet";
    static final String OTHER_MODEL = "deepseek-chat";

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
    PasswordHasher passwordHasher;

    private Cookie adminSession;
    private Cookie userSession;
    private final Fixture fx = new Fixture();

    @BeforeEach
    void setUp() throws Exception {
        fx.reset();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "adm_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        adminSession = cookie(boot, "MIQROKEY_SESSION");
        Cookie csrfCookie = cookie(boot, "MIQROKEY_CSRF");
        String csrfToken = csrfCookie != null ? csrfCookie.getValue() : "";
        Map<?, ?> bootBody = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        String tempPassword = (String) bootBody.get("temporaryPassword");
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(adminSession, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(new PasswordChangeRequest(tempPassword, "NewSecurePass1!"))))
                .andExpect(status().isOk());

        // A regular USER with a real password hash, logged in for the 403 checks.
        fx.insertRegularUser("NewSecurePass1!");
        MvcResult login = mockMvc
                .perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("regular_user", "NewSecurePass1!"))))
                .andExpect(status().isOk()).andReturn();
        userSession = cookie(login, "MIQROKEY_SESSION");
    }

    @AfterEach
    void tearDown() {
        fx.reset();
    }

    @Test
    @DisplayName("admin summary sees the whole tenant, unlike the self-service endpoint")
    void adminSummarySeesWholeTenant() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertOtherUsersKey();
        fx.insertPrices();
        fx.insertUsage(ownKey, "chatcmpl-own-1", 1_000L, 500L);
        fx.insertUsage(fx.otherKeyId, "chatcmpl-other-1", 9_000L, 9_000L);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "VIRTUAL_KEY").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groups.length()").value(2));
        // Both keys' requests are visible to the admin.
        mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.requests.upstream").value(2))
                .andExpect(jsonPath("$.totals.tokens.input").value(10_000))
                .andExpect(jsonPath("$.totals.tokens.output").value(9_500));
    }

    @Test
    @DisplayName("#1097: each cost split lands exactly on its own total, and the two splits cover different rows")
    void costSplitReconcilesWithItsTotals() throws Exception {
        fx.insertCatalogAndGrant();
        fx.insertPrices(); // INPUT 1.00 / OUTPUT 2.00 per 1M tokens
        UUID key = fx.createOwnKey();
        fx.insertUsage(key, "chatcmpl-split-up", 1_000_000L, 0L); // 1.00 reached the provider
        fx.insertUsageOnProject(key, fx.projectId, "chatcmpl-split-co", 0L, 500_000L, MODEL, Instant.now(),
                "COALESCED");

        String body = mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(adminSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode cost = objectMapper.readTree(body).path("totals").path("cost");

        // The console draws a bar under these figures; if the segments do not add up to
        // the number they sit under, the reader cannot tell a rounding artefact from a
        // discrepancy in the data. Exact compare — the parts are summed from the same
        // per-row amounts as the total.
        Assertions.assertThat(sumParts(cost.path("upstreamPaidParts")))
                .as("upstreamPaidParts must add up to upstreamPaid")
                .isEqualByComparingTo(cost.path("upstreamPaid").decimalValue());
        Assertions.assertThat(sumParts(cost.path("gatewayObservedParts")))
                .as("gatewayObservedParts must add up to gatewayObserved")
                .isEqualByComparingTo(cost.path("gatewayObserved").decimalValue());

        // The coalesced row was served by the gateway, never paid upstream: it belongs
        // to
        // the observed split only. One split could not describe both totals.
        Assertions.assertThat(cost.path("upstreamPaid").decimalValue()).isEqualByComparingTo("1");
        Assertions.assertThat(cost.path("gatewayObserved").decimalValue()).isEqualByComparingTo("2");
        Assertions.assertThat(cost.path("gatewayObservedParts").path("output").decimalValue())
                .isEqualByComparingTo("1");
        Assertions.assertThat(cost.path("upstreamPaidParts").path("output").decimalValue()).isEqualByComparingTo("0");
        Assertions.assertThat(cost.path("upstreamPaidParts").path("input").decimalValue()).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("ADR-0028 D5: one per-call kind priced and the other not is PARTIAL, not UNAVAILABLE")
    void onePerCallKindPricedDoesNotCollapseTheGroup() throws Exception {
        fx.insertCatalogAndGrant();
        fx.insertPerCallPrice("WEB_SEARCH_CALL", "2.00");
        UUID key = fx.createOwnKey();
        // Search priced, fetch unpriced, no token usage. If `anyPriced` had been left
        // without the per-call terms, this row would count as an unavailable event and
        // the group would read UNAVAILABLE instead of PARTIAL.
        fx.insertUsageWithToolCounts(key, "chatcmpl-mixed-call-kinds", 0L, 0L, 1L, 1L, 2L);

        String body = mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(adminSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode totals = objectMapper.readTree(body).path("totals");

        Assertions.assertThat(totals.path("pricingStatus").asText()).isEqualTo("PARTIAL");
        Assertions.assertThat(totals.path("unpriced").path("unpricedWebFetchCalls").asLong()).isEqualTo(1);
        Assertions.assertThat(totals.path("unpriced").path("unpricedWebSearchCalls").asLong()).isZero();
        Assertions.assertThat(totals.path("cost").path("upstreamPaid").decimalValue()).isEqualByComparingTo("2");
    }

    private static BigDecimal sumParts(JsonNode parts) {
        return parts.path("input").decimalValue().add(parts.path("output").decimalValue())
                .add(parts.path("cacheRead").decimalValue()).add(parts.path("cacheCreation").decimalValue())
                .add(parts.path("webSearch").decimalValue()).add(parts.path("webFetch").decimalValue());
    }

    @Test
    @DisplayName("ADR-0028 D8: per-call cost joins the figure undivided, and the split still reconciles")
    void perCallCostReconcilesWithoutDivision() throws Exception {
        fx.insertCatalogAndGrant();
        fx.insertPrices(); // INPUT 1.00 / OUTPUT 2.00 per 1M tokens, USD
        fx.insertPerCallPrice("WEB_SEARCH_CALL", "2.00");
        UUID key = fx.createOwnKey();
        // 1M input tokens (1.00) + 3 web searches at 2.00 = 7.00. A /1e6 on the
        // per-call part would report 0.000006 instead of 6.
        fx.insertUsageWithToolCounts(key, "chatcmpl-per-call", 1_000_000L, 0L, 3L, null, 3L);

        String body = mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(adminSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode totals = objectMapper.readTree(body).path("totals");
        JsonNode cost = totals.path("cost");

        Assertions.assertThat(cost.path("upstreamPaidParts").path("webSearch").decimalValue())
                .isEqualByComparingTo("6");
        Assertions.assertThat(cost.path("upstreamPaid").decimalValue()).isEqualByComparingTo("7");
        Assertions.assertThat(sumParts(cost.path("upstreamPaidParts")))
                .as("the per-call part must add up with the token parts")
                .isEqualByComparingTo(cost.path("upstreamPaid").decimalValue());
        Assertions.assertThat(sumParts(cost.path("gatewayObservedParts")))
                .isEqualByComparingTo(cost.path("gatewayObserved").decimalValue());
        Assertions.assertThat(totals.path("pricingStatus").asText()).isEqualTo("COMPLETE");
    }

    @Test
    @DisplayName("ADR-0028 D5: unpriced per-call usage makes the group PARTIAL and names the gap")
    void unpricedPerCallUsageIsNotComplete() throws Exception {
        fx.insertCatalogAndGrant();
        fx.insertPrices();
        UUID key = fx.createOwnKey();
        fx.insertUsageWithToolCounts(key, "chatcmpl-unpriced-tools", 1_000_000L, 0L, 2L, null, 2L);

        String body = mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(adminSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode totals = objectMapper.readTree(body).path("totals");

        Assertions.assertThat(totals.path("pricingStatus").asText())
                .as("2 reported web searches with no price are not free").isEqualTo("PARTIAL");
        Assertions.assertThat(totals.path("unpriced").path("unpricedWebSearchCalls").asLong()).isEqualTo(2);
        Assertions.assertThat(totals.path("cost").path("upstreamPaid").decimalValue()).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("ADR-0028 D5: unknown tool kinds surface as a residual and block COMPLETE")
    void unknownToolKindsSurfaceInTheGap() throws Exception {
        fx.insertCatalogAndGrant();
        fx.insertPrices();
        UUID key = fx.createOwnKey();
        // The total says 4, the only named kind says 1: 3 calls of an unknown kind.
        fx.insertUsageWithToolCounts(key, "chatcmpl-unknown-tools", 1_000_000L, 0L, 1L, null, 4L);

        String body = mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(adminSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode totals = objectMapper.readTree(body).path("totals");

        Assertions.assertThat(totals.path("pricingStatus").asText()).isEqualTo("PARTIAL");
        Assertions.assertThat(totals.path("unpriced").path("unknownToolCalls").asLong()).isEqualTo(3);
        Assertions.assertThat(totals.path("unpriced").path("unpricedWebSearchCalls").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("admin summary filters by user")
    void adminSummaryFiltersByUser() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertOtherUsersKey();
        fx.insertPrices();
        fx.insertUsage(ownKey, "chatcmpl-own-1", 1_000L, 500L);
        fx.insertUsage(fx.otherKeyId, "chatcmpl-other-1", 9_000L, 9_000L);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("userId", fx.userId.toString()).cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totals.requests.upstream").value(1))
                .andExpect(jsonPath("$.totals.tokens.input").value(1_000));
        mockMvc.perform(
                get("/api/v1/admin/usage/summary").param("userId", fx.otherUserId.toString()).cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totals.requests.upstream").value(1))
                .andExpect(jsonPath("$.totals.tokens.input").value(9_000));
    }

    @Test
    @DisplayName("admin summary filters by model and by virtual key")
    void adminSummaryFiltersByModelAndKey() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        fx.insertUsage(ownKey, "chatcmpl-own-1", 1_000L, 500L);
        fx.insertUsage(ownKey, "chatcmpl-own-2", 200L, 100L, MODEL);
        fx.insertUsage(ownKey, "chatcmpl-other-model", 7_000L, 3_000L, OTHER_MODEL);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("modelId", OTHER_MODEL).cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totals.requests.upstream").value(1))
                .andExpect(jsonPath("$.totals.tokens.input").value(7_000));
        mockMvc.perform(
                get("/api/v1/admin/usage/summary").param("virtualKeyId", ownKey.toString()).cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totals.requests.upstream").value(3));
    }

    @Test
    @DisplayName("#1234: subscriptionId narrows to one subscription through its keys' credentials — and the numbers differ per subscription")
    void adminSummaryFiltersBySubscription() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertSecondSubscriptionWithKey();
        fx.insertPrices();
        // Two subscriptions, two keys, deliberately different figures: a filter that
        // never narrows would return the same (summed) numbers for both calls.
        fx.insertUsage(ownKey, "chatcmpl-sub-a", 1_000L, 500L);
        fx.insertUsageForSecondSubscription("chatcmpl-sub-b", 9_000L, 9_000L);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("subscriptionId", fx.subscriptionId.toString())
                .cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.requests.upstream").value(1))
                .andExpect(jsonPath("$.totals.tokens.input").value(1_000))
                .andExpect(jsonPath("$.totals.tokens.output").value(500));
        mockMvc.perform(get("/api/v1/admin/usage/summary").param("subscriptionId", fx.secondSubscriptionId.toString())
                .cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.requests.upstream").value(1))
                .andExpect(jsonPath("$.totals.tokens.input").value(9_000))
                .andExpect(jsonPath("$.totals.tokens.output").value(9_000));
        // The counter-check: without the filter the same events aggregate to their sum,
        // so the two calls above are measuring the filter and not an empty window.
        mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.requests.upstream").value(2))
                .andExpect(jsonPath("$.totals.tokens.input").value(10_000))
                .andExpect(jsonPath("$.totals.tokens.output").value(9_500));
    }

    @Test
    @DisplayName("admin records filter and paginate over the whole tenant")
    void adminRecordsFilterAndPaginate() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertOtherUsersKey();
        fx.insertUsage(ownKey, "chatcmpl-own-1", 1_000L, 500L);
        fx.insertUsage(fx.otherKeyId, "chatcmpl-other-1", 9_000L, 9_000L);

        mockMvc.perform(get("/api/v1/admin/usage/records").cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items.length()").value(2));
        mockMvc.perform(
                get("/api/v1/admin/usage/records").param("userId", fx.otherUserId.toString()).cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].providerRequestId").value("chatcmpl-other-1"));
    }

    /**
     * #1368, half one: the console walks the detail list with {@code nextCursor},
     * not with page numbers. Rows removed from the stretch the walk has already
     * handed out must not shift the rows behind them out of reach — under
     * {@code OFFSET} they do exactly that, and the walk silently skips them.
     */
    @Test
    @DisplayName("#1368: a cursor walk skips nothing when rows are deleted behind it mid-walk")
    void cursorWalkSurvivesRowsDeletedMidWalk() throws Exception {
        UUID key = seedCursorWalkRows();
        List<String> deleted = List.of(seedId(5), seedId(6), seedId(7), seedId(8), seedId(9));

        Walk walk = walkRecords(key, 10, pageNo -> {
            if (pageNo == 1) {
                // Page 1, already handed out: under OFFSET their removal pulls five later rows
                // up past the next OFFSET window, and those five are never returned.
                for (String id : deleted) {
                    jdbc.update("DELETE FROM usage_event WHERE provider_request_id = :id",
                            new MapSqlParameterSource("id", id));
                }
            }
        });

        Assertions.assertThat(walk.firstCursor()).as("page 1 of a 60-row window must offer a cursor").isNotNull();
        Assertions.assertThat(walk.sawCursorRoundTrip()).as("the walk must really resend a non-null before").isTrue();
        Assertions.assertThat(walk.seenOrder()).as("no row may be handed out twice").doesNotHaveDuplicates();
        Assertions.assertThat(walk.missing()).as("rows still in the table that no page ever returned").isEmpty();
        Assertions.assertThat(walk.phantoms()).as("the only rows gone from the table are the ones this test deleted")
                .containsExactlyInAnyOrderElementsOf(deleted);
    }

    /**
     * #1368, half two: rows inserted above the walk's boundary must not make it
     * hand a row out a second time. {@code OFFSET} re-reads them, because the
     * insertion pushes the window down by one. A keyset walk only ever moves the
     * boundary it already holds.
     */
    @Test
    @DisplayName("#1368: a cursor walk repeats nothing when rows are inserted above it mid-walk")
    void cursorWalkSurvivesRowsInsertedMidWalk() throws Exception {
        UUID key = seedCursorWalkRows();
        List<String> inserted = List.of("ph76-new-00", "ph76-new-01");

        Walk walk = walkRecords(key, 10, pageNo -> {
            if (pageNo == 1) {
                // Newer than every row already handed out, so OFFSET would push page 2 down and
                // re-read two rows page 1 already returned.
                fx.insertUsage(key, inserted.get(0), 100L, 10L, MODEL, CURSOR_WALK_BASE.plusSeconds(10));
                fx.insertUsage(key, inserted.get(1), 100L, 10L, MODEL, CURSOR_WALK_BASE.plusSeconds(11));
            }
        });

        Assertions.assertThat(walk.firstCursor()).as("page 1 of a 60-row window must offer a cursor").isNotNull();
        Assertions.assertThat(walk.sawCursorRoundTrip()).as("the walk must really resend a non-null before").isTrue();
        Assertions.assertThat(walk.seenOrder()).as("no row may be handed out twice").doesNotHaveDuplicates();
        Assertions.assertThat(walk.phantoms()).as("nothing was deleted, so nothing may disappear").isEmpty();
        Set<String> neverSeen = new TreeSet<>(walk.dbIds());
        neverSeen.removeAll(walk.seen());
        Assertions.assertThat(neverSeen)
                .as("rows created above the boundary after the walk started are out of its "
                        + "scope; every other row must be returned exactly once")
                .containsExactlyInAnyOrderElementsOf(inserted);
    }

    @Test
    @DisplayName("records carry provider name, per-row cost, first byte and protocol (#758)")
    void recordsCarryLifecycleEnrichment() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        Instant pricedAt = Instant.now().minusSeconds(120);
        Instant unpricedAt = Instant.now().minusSeconds(60);
        // Priced row: 1000×1.00/1e6 + 500×2.00/1e6 = 0.002 USD; priced and fully wired.
        fx.insertUsageWithGatewayId(ownKey, "chatcmpl-enr-1", "greq-enr-1", 1_000L, 500L, MODEL, pricedAt);
        fx.insertLifecycle(ownKey, "greq-enr-1", "SUCCEEDED", 210L, 4_900L, pricedAt);
        // Unpriced model (no snapshot): priced=false; failure terminal without a first
        // byte.
        fx.insertUsageWithGatewayId(ownKey, "chatcmpl-enr-2", "greq-enr-2", 7_000L, 3_000L, OTHER_MODEL, unpricedAt);
        fx.insertLifecycle(ownKey, "greq-enr-2", "UPSTREAM_REJECTED", null, 1_200L, unpricedAt);

        MvcResult r = mockMvc.perform(get("/api/v1/admin/usage/records").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2)).andReturn();
        // Newest first: unpriced OTHER_MODEL row, then the priced MODEL row.
        JsonNode items = objectMapper.readTree(r.getResponse().getContentAsString()).path("items");
        JsonNode unpriced = items.get(0);
        JsonNode priced = items.get(1);

        Assertions.assertThat(unpriced.path("modelId").asText()).isEqualTo(OTHER_MODEL);
        Assertions.assertThat(unpriced.path("providerProductName").asText()).isEqualTo("Test Product");
        Assertions.assertThat(unpriced.path("priced").asBoolean()).isFalse();
        Assertions.assertThat(unpriced.path("requestStatus").asText()).isEqualTo("UPSTREAM_REJECTED");
        Assertions.assertThat(unpriced.path("ttfbMs").isNull()).isTrue();

        Assertions.assertThat(priced.path("modelId").asText()).isEqualTo(MODEL);
        Assertions.assertThat(priced.path("priced").asBoolean()).isTrue();
        Assertions.assertThat(priced.path("cost").decimalValue()).isEqualByComparingTo("0.002");
        Assertions.assertThat(priced.path("ttfbMs").asLong()).isEqualTo(210L);
        Assertions.assertThat(priced.path("wireProtocol").asText()).isEqualTo("ANTHROPIC_MESSAGES");
        Assertions.assertThat(priced.path("requestStatus").asText()).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("#1128/#1139: records carry the attribution ruling, its candidate cardinality and the claim it judged")
    void recordsCarryAttribution() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        Instant attributedAt = Instant.now().minusSeconds(120);
        Instant plainAt = Instant.now().minusSeconds(60);
        // The gateway writes the ruling, the candidate cardinality and the claim side
        // by side. A row with none of them is one written before V54 (or outside the
        // proxy path) — every authenticated proxy request walks the ladder, so this
        // fixture is that older shape, not a single-binding key.
        fx.insertAttributedUsage(ownKey, "chatcmpl-attr", 10L, 5L, attributedAt, "RESOLVED_HEADER", 2, "prompt_url",
                "HIGH");
        fx.insertUsage(ownKey, "chatcmpl-plain", 10L, 5L, MODEL, plainAt);

        MvcResult r = mockMvc.perform(get("/api/v1/admin/usage/records").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2)).andReturn();
        JsonNode items = objectMapper.readTree(r.getResponse().getContentAsString()).path("items");
        JsonNode plain = items.get(0); // newest first
        JsonNode attributed = items.get(1);

        Assertions.assertThat(attributed.path("resolutionStatus").asText()).isEqualTo("RESOLVED_HEADER");
        Assertions.assertThat(attributed.path("resolutionCandidates").asInt()).isEqualTo(2);
        Assertions.assertThat(attributed.path("claimSource").asText()).isEqualTo("prompt_url");
        Assertions.assertThat(attributed.path("claimConfidence").asText()).isEqualTo("HIGH");
        // #1426: the client's verdict rides with the other claim fields (null here —
        // the fixture row predates that header — and present-and-null on the plain
        // row).
        Assertions.assertThat(attributed.path("claimStatus").isNull()).isTrue();
        Assertions.assertThat(plain.path("claimStatus").isNull()).isTrue();
        // #1139: the wire value is the stored value — read the column back and compare,
        // so a mapper that hardcodes or swaps the field cannot pass this.
        Integer stored = jdbc.queryForObject(
                "SELECT resolution_candidates FROM usage_event WHERE provider_request_id = 'chatcmpl-attr'",
                new MapSqlParameterSource(), Integer.class);
        Assertions.assertThat(stored).isEqualTo(attributed.path("resolutionCandidates").asInt());
        // Null, not "" — and present rather than omitted: a reader has to be able to
        // tell
        // "no attribution recorded" from "the field is not in this response".
        Assertions.assertThat(plain.path("resolutionStatus").isNull()).isTrue();
        Assertions.assertThat(plain.path("resolutionCandidates").isNull()).isTrue();
        Assertions.assertThat(plain.path("claimSource").isNull()).isTrue();
        Assertions.assertThat(plain.path("claimConfidence").isNull()).isTrue();
    }

    @Test
    @DisplayName("records survive a product missing from the catalog (LEFT JOIN, never inner) (#758)")
    void recordsSurviveMissingCatalogProduct() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertUsageWithOrphanProduct(ownKey, "chatcmpl-orphan", "greq-orphan", 100L, 50L, Instant.now());

        MvcResult r = mockMvc.perform(get("/api/v1/admin/usage/records").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1)).andReturn();
        JsonNode item = objectMapper.readTree(r.getResponse().getContentAsString()).path("items").get(0);
        Assertions.assertThat(item.path("inputTokens").asLong()).isEqualTo(100L);
        Assertions.assertThat(item.path("providerProductName").isNull()).isTrue();
    }

    @Test
    @DisplayName("latency percentiles are reported once the group has enough samples, and are null below the floor")
    void latencyPercentilesRespectTheSampleFloor() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        Instant t = Instant.now().minusSeconds(300);

        // 100 calls: durations 1..100 ms. The median is ~50, the p99 ~99 — values the
        // mean cannot express, and that a short sample could not support either.
        for (int i = 1; i <= 100; i++) {
            String gid = "greq-pct-" + i;
            fx.insertUsageWithGatewayId(ownKey, "chatcmpl-pct-" + i, gid, 100L, 10L, MODEL, t);
            fx.insertLifecycle(ownKey, gid, "SUCCEEDED", (long) i, (long) i, t);
        }

        MvcResult r = mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "MODEL").cookie(adminSession))
                .andExpect(status().isOk()).andReturn();
        JsonNode outcomes = objectMapper.readTree(r.getResponse().getContentAsString()).path("groups").get(0)
                .path("outcomes");
        long p50 = outcomes.path("durationP50Ms").asLong();
        long p99 = outcomes.path("durationP99Ms").asLong();
        Assertions.assertThat(p50).as("median of 1..100").isBetween(45L, 55L);
        Assertions.assertThat(p99).as("p99 of 1..100 must be in the tail, far above the median").isGreaterThan(p50)
                .isGreaterThanOrEqualTo(95L);

        // The totals row cannot report percentiles: a percentile is not mergeable from
        // group percentiles, so it stays absent rather than showing a plausible lie.
        JsonNode totalsOutcomes = objectMapper.readTree(r.getResponse().getContentAsString()).path("totals")
                .path("outcomes");
        Assertions.assertThat(totalsOutcomes.path("durationP99Ms").isNull()).as("totals must not invent a p99")
                .isTrue();
    }

    @Test
    @DisplayName("a group below the sample floor reports no percentiles at all")
    void percentilesAreNullBelowTheSampleFloor() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        Instant t = Instant.now().minusSeconds(300);

        // Three samples: a "p99" here is just the largest of three, not a tail.
        for (int i = 1; i <= 3; i++) {
            String gid = "greq-few-" + i;
            fx.insertUsageWithGatewayId(ownKey, "chatcmpl-few-" + i, gid, 100L, 10L, MODEL, t);
            fx.insertLifecycle(ownKey, gid, "SUCCEEDED", (long) i, (long) i, t);
        }

        MvcResult r = mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "MODEL").cookie(adminSession))
                .andExpect(status().isOk()).andReturn();
        JsonNode outcomes = objectMapper.readTree(r.getResponse().getContentAsString()).path("groups").get(0)
                .path("outcomes");
        Assertions.assertThat(outcomes.path("durationP99Ms").isNull()).as("too few samples to claim a tail").isTrue();
        Assertions.assertThat(outcomes.path("durationP50Ms").isNull()).isTrue();
    }

    @Test
    @DisplayName("groupBy=PRODUCT carries success rate and average latency from the lifecycle (#758)")
    void productGroupByCarriesOutcomes() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        Instant t = Instant.now().minusSeconds(300);
        // Four forwarded calls: two succeeded (ttfb 1s / 2s), one upstream failure, one
        // client cancel.
        fx.insertUsageWithGatewayId(ownKey, "chatcmpl-out-1", "greq-out-1", 100L, 10L, MODEL, t);
        fx.insertLifecycle(ownKey, "greq-out-1", "SUCCEEDED", 1_000L, 3_000L, t);
        fx.insertUsageWithGatewayId(ownKey, "chatcmpl-out-2", "greq-out-2", 100L, 10L, MODEL, t);
        fx.insertLifecycle(ownKey, "greq-out-2", "SUCCEEDED", 2_000L, 5_000L, t);
        fx.insertUsageWithGatewayId(ownKey, "chatcmpl-out-3", "greq-out-3", 100L, 10L, MODEL, t);
        fx.insertLifecycle(ownKey, "greq-out-3", "UPSTREAM_REJECTED", null, 7_000L, t);
        fx.insertUsageWithGatewayId(ownKey, "chatcmpl-out-4", "greq-out-4", 100L, 10L, MODEL, t);
        fx.insertLifecycle(ownKey, "greq-out-4", "CLIENT_CANCELLED", null, 1_000L, t);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "PRODUCT").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groups.length()").value(1))
                .andExpect(jsonPath("$.groups[0].label").value("Test Product"))
                .andExpect(jsonPath("$.groups[0].requests.upstream").value(4))
                // succeeded = forwarded − failed − cancelled = 4 − 1 − 1
                .andExpect(jsonPath("$.groups[0].outcomes.succeeded").value(2))
                .andExpect(jsonPath("$.groups[0].outcomes.failed").value(1))
                .andExpect(jsonPath("$.groups[0].outcomes.cancelled").value(1))
                // avg over the four durations (3000+5000+7000+1000)/4 = 4000
                .andExpect(jsonPath("$.groups[0].outcomes.avgDurationMs").value(4_000))
                // ttfb averaged over the two rows that observed it: (1000+2000)/2 = 1500
                .andExpect(jsonPath("$.groups[0].outcomes.avgTtfbMs").value(1_500))
                .andExpect(jsonPath("$.totals.outcomes.succeeded").value(2));
    }

    @Test
    @DisplayName("a call that started before the window but finished inside it keeps its outcome (#1132)")
    void lifecycleSurvivesLeftEdgeOfWindow() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        // The window a report asks for: one hour. The fact row is selected on
        // occurred_at, which ProxyController stamps when the response completes;
        // the lifecycle row carries started_at, stamped before the upstream call.
        Instant from = Instant.parse("2026-09-15T10:00:00Z");
        Instant to = from.plusSeconds(3_600);
        Instant completedAt = from.plusSeconds(5);
        // One forwarded call: started 10s before the window, completed 5s inside it,
        // rejected upstream (no first byte) after 15s.
        fx.insertUsageWithGatewayId(ownKey, "chatcmpl-bd-1", "greq-bd-1", 100L, 10L, MODEL, completedAt);
        fx.insertLifecycle(ownKey, "greq-bd-1", "UPSTREAM_REJECTED", null, 15_000L, completedAt.minusSeconds(15));

        // The report for that window: one forwarded request, and it failed.
        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "PRODUCT").param("from", from.toString())
                .param("to", to.toString()).cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.groups.length()").value(1))
                .andExpect(jsonPath("$.groups[0].requests.upstream").value(1))
                .andExpect(jsonPath("$.groups[0].outcomes.failed").value(1))
                .andExpect(jsonPath("$.groups[0].outcomes.succeeded").value(0))
                // The dropped lifecycle row also left the duration average: its one
                // sample is the only one in the window.
                .andExpect(jsonPath("$.groups[0].outcomes.avgDurationMs").value(15_000));

        // The detail list of the same window must describe the same call the same way.
        MvcResult r = mockMvc
                .perform(get("/api/v1/admin/usage/records").param("from", from.toString()).param("to", to.toString())
                        .cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1)).andReturn();
        JsonNode item = objectMapper.readTree(r.getResponse().getContentAsString()).path("items").get(0);
        Assertions.assertThat(item.path("requestStatus").asText()).isEqualTo("UPSTREAM_REJECTED");
        Assertions.assertThat(item.path("wireProtocol").asText()).isEqualTo("ANTHROPIC_MESSAGES");
    }

    @Test
    @DisplayName("regular users are forbidden from admin usage endpoints")
    void nonAdminForbidden() throws Exception {
        mockMvc.perform(get("/api/v1/admin/usage/summary").cookie(userSession)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/usage/records").cookie(userSession)).andExpect(status().isForbidden());
        // Anonymous is rejected at the session layer.
        mockMvc.perform(get("/api/v1/admin/usage/summary")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("admin usage endpoints validate parameters like the self-service ones")
    void validationErrors() throws Exception {
        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "bogus").cookie(adminSession))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("GROUP_BY_INVALID"));
        mockMvc.perform(get("/api/v1/admin/usage/records").param("page", "0").cookie(adminSession))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PAGE_INVALID"));
        mockMvc.perform(get("/api/v1/admin/usage/records").param("from", "2026-01-01T00:00:00Z")
                .param("to", "2026-12-31T00:00:00Z").cookie(adminSession)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TIME_RANGE_TOO_WIDE"));
        // Malformed UUID filters are rejected as bad requests.
        mockMvc.perform(get("/api/v1/admin/usage/records").param("userId", "not-a-uuid").cookie(adminSession))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Cookie cookie(MvcResult r, String name) {
        if (r.getResponse().getCookies() == null)
            return null;
        for (Cookie c : r.getResponse().getCookies())
            if (name.equals(c.getName()))
                return c;
        return null;
    }

    private final class Fixture {
        final UUID tenantId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        final UUID providerId = UUID.randomUUID();
        final UUID productId = UUID.randomUUID();
        final UUID subscriptionId = UUID.randomUUID();
        final UUID credentialId = UUID.randomUUID();
        final UUID projectId = UUID.randomUUID();
        final UUID grantId = UUID.randomUUID();
        final UUID userId = UUID.randomUUID();
        final UUID otherUserId = UUID.randomUUID();
        final UUID otherKeyId = UUID.randomUUID();
        final UUID secondProjectId = UUID.randomUUID();
        final UUID secondSubscriptionId = UUID.randomUUID();
        final UUID secondCredentialId = UUID.randomUUID();
        final UUID secondGrantId = UUID.randomUUID();
        final UUID secondKeyId = UUID.randomUUID();

        void reset() {
            for (String table : List.of("usage_event", "cache_hit_event", "cache_entry", "request_usage_records",
                    "price_snapshot", "virtual_key_models", "key_project_binding", "model_approval", "virtual_keys",
                    "project_provider_grant_models", "project_provider_grants", "unattributed_policy",
                    "upstream_credential_versions", "upstream_credentials", "plan_seats", "upstream_subscriptions",
                    "project_memberships", "project_repositories", "projects", "provider_products", "providers",
                    "admin_audit_events", "team_memberships", "teams", "user_sessions", "users")) {
                try {
                    jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
                } catch (Exception ignored) {
                    // Ordering above is child-first for the canonical migration set.
                }
            }
        }

        void insertRegularUser(String password) {
            MapSqlParameterSource p = new MapSqlParameterSource("id", userId).addValue("tenantId", tenantId)
                    .addValue("hash", passwordHasher.hash(password));
            jdbc.update("""
                    INSERT INTO users (id, tenant_id, username, display_name, password_hash, role, status,
                                       must_change_password, version)
                    VALUES (:id, :tenantId, 'regular_user', 'Regular', :hash, 'USER', 'ACTIVE', FALSE, 0)
                    """, p);
        }

        void insertCatalogAndGrant() {
            jdbc.update("""
                    INSERT INTO providers (id, slug, display_name, status, version)
                    VALUES (:id, 'test-provider', 'Test Provider', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", providerId));
            jdbc.update("""
                    INSERT INTO provider_products
                        (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                         supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                    VALUES (:productId, :providerId, 'test-product', 'Test Product', 'PAYG', 'SINGLE_SHARED',
                            '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
                    """, new MapSqlParameterSource("productId", productId).addValue("providerId", providerId));
            jdbc.update("""
                    INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                    VALUES (:projectId, :tenantId, 'P1', 'Project One', 'ACTIVE', 'core-ai', 0)
                    """, new MapSqlParameterSource("projectId", projectId).addValue("tenantId", tenantId));
            jdbc.update("""
                    INSERT INTO upstream_subscriptions
                        (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                    VALUES (:id, :tenantId, :productId, 'Sub', 'PAYG', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", subscriptionId).addValue("tenantId", tenantId)
                    .addValue("productId", productId));
            jdbc.update("""
                    INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                    VALUES (:id, :tenantId, :subscriptionId, 'Cred', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", credentialId).addValue("tenantId", tenantId)
                    .addValue("subscriptionId", subscriptionId));
            jdbc.update("""
                    INSERT INTO project_provider_grants
                        (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by,
                         version)
                    VALUES (:grantId, :tenantId, :projectId, :productId, :credentialId, 'ACTIVE',
                            '00000000-0000-0000-0000-000000000000', 0)
                    """,
                    new MapSqlParameterSource("grantId", grantId).addValue("tenantId", tenantId)
                            .addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", credentialId));
            jdbc.update("""
                    INSERT INTO project_provider_grant_models (tenant_id, grant_id, model_id)
                    VALUES (:tenantId, :grantId, :model)
                    """, new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", grantId).addValue("model",
                    MODEL));
        }

        /** A key owned by {@link #userId} (the fixture's regular user). */
        UUID createOwnKey() {
            UUID keyId = UUID.randomUUID();
            MapSqlParameterSource p = new MapSqlParameterSource("keyId", keyId).addValue("tenantId", tenantId)
                    .addValue("userId", userId).addValue("projectId", projectId).addValue("grantId", grantId)
                    .addValue("credentialId", credentialId);
            jdbc.update("""
                    INSERT INTO virtual_keys
                        (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id, project_id,
                         grant_id, upstream_credential_id, purpose, name, cache_policy, status, version)
                    VALUES (:keyId, :tenantId, 'pk-own', decode('00', 'hex'), 'pre', '0001', :userId,
                            :projectId, :grantId, :credentialId, 'CLAUDE_CODE', 'own', 'DISABLED', 'ACTIVE', 0)
                    """, p);
            return keyId;
        }

        /** A key owned by another user, with a login-able account. */
        void insertOtherUsersKey() {
            MapSqlParameterSource p = new MapSqlParameterSource();
            p.addValue("otherUserId", otherUserId).addValue("tenantId", tenantId).addValue("otherKeyId", otherKeyId)
                    .addValue("projectId", projectId).addValue("grantId", grantId)
                    .addValue("credentialId", credentialId).addValue("hash", passwordHasher.hash("NewSecurePass1!"));
            jdbc.update("""
                    INSERT INTO users (id, tenant_id, username, display_name, password_hash, role, status,
                                       must_change_password, version)
                    VALUES (:otherUserId, :tenantId, 'other_user', 'Other', :hash, 'USER', 'ACTIVE', FALSE, 0)
                    """, p);
            jdbc.update("""
                    INSERT INTO virtual_keys
                        (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id, project_id,
                         grant_id, upstream_credential_id, purpose, name, cache_policy, status, version)
                    VALUES (:otherKeyId, :tenantId, 'pk-other', decode('00', 'hex'), 'pre', '0000', :otherUserId,
                            :projectId, :grantId, :credentialId, 'CLAUDE_CODE', 'other', 'DISABLED', 'ACTIVE', 0)
                    """, p);
        }

        void insertPrices() {
            Instant effective = Instant.parse("2026-01-01T00:00:00Z");
            jdbc.update(
                    """
                            INSERT INTO price_snapshot
                                (id, provider_product_id, model_id, price_dimension, currency, unit_price, effective_from, source,
                                 created_at)
                            VALUES (:id, :productId, :model, 'INPUT', 'USD', 1.00, :effective, 'MANUAL', now())
                            """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", productId)
                            .addValue("model", MODEL).addValue("effective", Timestamp.from(effective)));
            jdbc.update(
                    """
                            INSERT INTO price_snapshot
                                (id, provider_product_id, model_id, price_dimension, currency, unit_price, effective_from, source,
                                 created_at)
                            VALUES (:id, :productId, :model, 'OUTPUT', 'USD', 2.00, :effective, 'MANUAL', now())
                            """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", productId)
                            .addValue("model", MODEL).addValue("effective", Timestamp.from(effective)));
        }

        /**
         * A product-level per-call price (ADR-0028): wildcard model, PER_CALL, flat.
         */
        void insertPerCallPrice(String dimension, String unitPrice) {
            Instant effective = Instant.parse("2026-01-01T00:00:00Z");
            jdbc.update(
                    """
                            INSERT INTO price_snapshot
                                (id, provider_product_id, model_id, price_dimension, price_unit, currency, unit_price,
                                 effective_from, source, created_at)
                            VALUES (:id, :productId, '*', :dimension, 'PER_CALL', 'USD', :unitPrice, :effective, 'MANUAL', now())
                            """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("productId", productId)
                            .addValue("dimension", dimension).addValue("unitPrice", new BigDecimal(unitPrice))
                            .addValue("effective", Timestamp.from(effective)));
        }

        /**
         * One usage row with the per-kind tool counters (ADR-0028 D4); any counter may
         * be null, which is the "not reported" fact.
         */
        void insertUsageWithToolCounts(UUID keyId, String providerRequestId, long input, long output,
                Long webSearchCalls, Long webFetchCalls, Long serverToolCalls) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at,
                         web_search_calls, web_fetch_calls, server_tool_calls)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            'UPSTREAM', :input, :output, :total, 42, 200, TRUE, FALSE, 'greq', :occurredAt,
                            :webSearchCalls, :webFetchCalls, :serverToolCalls)
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("providerRequestId", providerRequestId).addValue("keyId", keyId)
                            .addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", credentialId).addValue("model", MODEL).addValue("input", input)
                            .addValue("output", output).addValue("total", input + output)
                            .addValue("webSearchCalls", webSearchCalls).addValue("webFetchCalls", webFetchCalls)
                            .addValue("serverToolCalls", serverToolCalls)
                            .addValue("occurredAt", Timestamp.from(Instant.now())));
        }

        void insertUsage(UUID keyId, String providerRequestId, long input, long output) {
            insertUsage(keyId, providerRequestId, input, output, MODEL);
        }

        void insertUsage(UUID keyId, String providerRequestId, long input, long output, String model) {
            insertUsage(keyId, providerRequestId, input, output, model, Instant.now());
        }

        void insertUsage(UUID keyId, String providerRequestId, long input, long output, String model,
                Instant occurredAt) {
            insertUsageOnProject(keyId, projectId, providerRequestId, input, output, model, occurredAt);
        }

        /** Usage on an explicit project (#634 hourly cross-tab tests). */
        void insertUsageOnProject(UUID keyId, UUID onProjectId, String providerRequestId, long input, long output,
                Instant occurredAt) {
            insertUsageOnProject(keyId, onProjectId, providerRequestId, input, output, MODEL, occurredAt);
        }

        void insertUsageOnProject(UUID keyId, UUID onProjectId, String providerRequestId, long input, long output,
                String model, Instant occurredAt) {
            insertUsageOnProject(keyId, onProjectId, providerRequestId, input, output, model, occurredAt, "UPSTREAM");
        }

        /**
         * Same, with the row's cache level spelled out: a COALESCED row never reached
         * the provider, which is exactly the difference between the two cost splits
         * (#1097).
         */
        void insertUsageOnProject(UUID keyId, UUID onProjectId, String providerRequestId, long input, long output,
                String model, Instant occurredAt, String cacheLevel) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            :cacheLevel, :input, :output, :total, 42, 200, TRUE, FALSE, 'greq', :occurredAt)
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("providerRequestId", providerRequestId).addValue("keyId", keyId)
                            .addValue("projectId", onProjectId).addValue("productId", productId)
                            .addValue("credentialId", credentialId).addValue("model", model).addValue("input", input)
                            .addValue("output", output).addValue("total", input + output)
                            .addValue("cacheLevel", cacheLevel).addValue("occurredAt", Timestamp.from(occurredAt)));
        }

        /**
         * A usage row carrying the client session id (V54) — the column the session
         * dimension groups by. A null {@code sessionId} is the row shape of a client
         * that never sent {@code X-Claude-Code-Session-Id}.
         */
        void insertUsageWithSession(UUID keyId, String providerRequestId, long input, long output, String sessionId,
                Instant occurredAt) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at, session_id)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            'UPSTREAM', :input, :output, :total, 42, 200, TRUE, FALSE, 'greq', :occurredAt, :sessionId)
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("providerRequestId", providerRequestId).addValue("keyId", keyId)
                            .addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", credentialId).addValue("model", MODEL).addValue("input", input)
                            .addValue("output", output).addValue("total", input + output)
                            .addValue("occurredAt", Timestamp.from(occurredAt))
                            .addValue("sessionId", sessionId, java.sql.Types.VARCHAR));
        }

        /**
         * A second subscription on the same product, with its own credential, grant and
         * a key bound to that credential — the #1234 shape: usage reaches a
         * subscription through {@code virtual_keys.upstream_credential_id}, and the V1
         * consistency trigger requires the key's grant to name the same credential.
         */
        void insertSecondSubscriptionWithKey() {
            jdbc.update("""
                    INSERT INTO upstream_subscriptions
                        (id, tenant_id, provider_product_id, name, billing_mode, status, version)
                    VALUES (:id, :tenantId, :productId, 'Sub B', 'PAYG', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", secondSubscriptionId).addValue("tenantId", tenantId)
                    .addValue("productId", productId));
            jdbc.update("""
                    INSERT INTO upstream_credentials (id, tenant_id, subscription_id, credential_name, status, version)
                    VALUES (:id, :tenantId, :subscriptionId, 'Cred B', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", secondCredentialId).addValue("tenantId", tenantId)
                    .addValue("subscriptionId", secondSubscriptionId));
            jdbc.update("""
                    INSERT INTO project_provider_grants
                        (id, tenant_id, project_id, provider_product_id, upstream_credential_id, status, created_by,
                         version)
                    VALUES (:grantId, :tenantId, :projectId, :productId, :credentialId, 'ACTIVE',
                            '00000000-0000-0000-0000-000000000000', 0)
                    """,
                    new MapSqlParameterSource("grantId", secondGrantId).addValue("tenantId", tenantId)
                            .addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", secondCredentialId));
            jdbc.update("""
                    INSERT INTO project_provider_grant_models (tenant_id, grant_id, model_id)
                    VALUES (:tenantId, :grantId, :model)
                    """, new MapSqlParameterSource("tenantId", tenantId).addValue("grantId", secondGrantId)
                    .addValue("model", MODEL));
            jdbc.update("""
                    INSERT INTO virtual_keys
                        (id, tenant_id, public_key_id, secret_digest, display_prefix, last_four, user_id, project_id,
                         grant_id, upstream_credential_id, purpose, name, cache_policy, status, version)
                    VALUES (:keyId, :tenantId, 'pk-sub-b', decode('00', 'hex'), 'pre', '0002', :userId,
                            :projectId, :grantId, :credentialId, 'CLAUDE_CODE', 'sub-b', 'DISABLED', 'ACTIVE', 0)
                    """,
                    new MapSqlParameterSource("keyId", secondKeyId).addValue("tenantId", tenantId)
                            .addValue("userId", userId).addValue("projectId", projectId)
                            .addValue("grantId", secondGrantId).addValue("credentialId", secondCredentialId));
        }

        /** A usage row from the second subscription's key — its key, its credential. */
        void insertUsageForSecondSubscription(String providerRequestId, long input, long output) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            'UPSTREAM', :input, :output, :total, 42, 200, TRUE, FALSE, 'greq-sub-b', :occurredAt)
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("providerRequestId", providerRequestId).addValue("keyId", secondKeyId)
                            .addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", secondCredentialId).addValue("model", MODEL)
                            .addValue("input", input).addValue("output", output).addValue("total", input + output)
                            .addValue("occurredAt", Timestamp.from(Instant.now())));
        }

        /** A second project so the hour x project grouping is observable (#634). */
        void insertSecondProject() {
            jdbc.update("""
                    INSERT INTO projects (id, tenant_id, code, name, status, project_tag, version)
                    VALUES (:id, :tenantId, 'P2', 'Project Two', 'ACTIVE', 'core-ai-2', 0)
                    """, new MapSqlParameterSource("id", secondProjectId).addValue("tenantId", tenantId));
        }

        /**
         * A usage fact row with an explicit gateway request id so a lifecycle row can
         * be wired to it (#758).
         */
        void insertUsageWithGatewayId(UUID keyId, String providerRequestId, String gatewayRequestId, long input,
                long output, String model, Instant occurredAt) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            'UPSTREAM', :input, :output, :total, 42, 200, TRUE, FALSE, :greq, :occurredAt)
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("providerRequestId", providerRequestId).addValue("greq", gatewayRequestId)
                            .addValue("keyId", keyId).addValue("projectId", projectId).addValue("productId", productId)
                            .addValue("credentialId", credentialId).addValue("model", model).addValue("input", input)
                            .addValue("output", output).addValue("total", input + output)
                            .addValue("occurredAt", Timestamp.from(occurredAt)));
        }

        /**
         * A row shaped the way the gateway writes one after the CAA ladder ruled
         * (#1128): the server's resolution plus the client's claim, which is unverified
         * input.
         */
        void insertAttributedUsage(UUID keyId, String providerRequestId, long input, long output, Instant occurredAt,
                String resolutionStatus, Integer resolutionCandidates, String claimSource, String claimConfidence) {
            insertAttributedUsage(keyId, providerRequestId, input, output, occurredAt, resolutionStatus,
                    resolutionCandidates, claimSource, claimConfidence, null);
        }

        /** #1426 overload carrying the client's verdict header value. */
        void insertAttributedUsage(UUID keyId, String providerRequestId, long input, long output, Instant occurredAt,
                String resolutionStatus, Integer resolutionCandidates, String claimSource, String claimConfidence,
                String claimStatus) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at,
                         resolution_status, resolution_candidates, claim_source, claim_confidence, claim_status)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :productId, :credentialId, :model,
                            'UPSTREAM', :input, :output, :total, 42, 200, TRUE, FALSE, 'greq-attr', :occurredAt,
                            :resolutionStatus, :resolutionCandidates, :claimSource, :claimConfidence, :claimStatus)
                    """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                    .addValue("providerRequestId", providerRequestId).addValue("keyId", keyId)
                    .addValue("projectId", projectId).addValue("productId", productId)
                    .addValue("credentialId", credentialId).addValue("model", MODEL).addValue("input", input)
                    .addValue("output", output).addValue("total", input + output)
                    .addValue("occurredAt", Timestamp.from(occurredAt)).addValue("resolutionStatus", resolutionStatus)
                    .addValue("resolutionCandidates", resolutionCandidates).addValue("claimSource", claimSource)
                    .addValue("claimConfidence", claimConfidence).addValue("claimStatus", claimStatus));
        }

        /**
         * Usage on a product with no catalog row — {@code usage_event} carries no FK on
         * {@code provider_product_id}, and #709's fixtures seed exactly this shape. The
         * read side must keep such rows (LEFT JOIN, never inner) (#758).
         */
        void insertUsageWithOrphanProduct(UUID keyId, String providerRequestId, String gatewayRequestId, long input,
                long output, Instant occurredAt) {
            jdbc.update("""
                    INSERT INTO usage_event
                        (id, tenant_id, provider_request_id, virtual_key_id, project_id, provider_product_id,
                         credential_id, model_id, cache_level, input_tokens, output_tokens, total_tokens, latency_ms,
                         upstream_status_code, is_complete, usage_missing, gateway_request_id, occurred_at)
                    VALUES (:id, :tenantId, :providerRequestId, :keyId, :projectId, :orphanProductId, :credentialId,
                            :model, 'UPSTREAM', :input, :output, :total, 42, 200, TRUE, FALSE, :greq, :occurredAt)
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("providerRequestId", providerRequestId).addValue("greq", gatewayRequestId)
                            .addValue("keyId", keyId).addValue("projectId", projectId)
                            .addValue("orphanProductId", UUID.randomUUID()).addValue("credentialId", credentialId)
                            .addValue("model", MODEL).addValue("input", input).addValue("output", output)
                            .addValue("total", input + output).addValue("occurredAt", Timestamp.from(occurredAt)));
        }

        /**
         * The lifecycle trail row of one forwarded call (#758): what the stats read
         * enriches by gateway request id — protocol, first byte, terminal status.
         */
        void insertLifecycle(UUID keyId, String gatewayRequestId, String requestStatus, Long ttfbMs, Long durationMs,
                Instant startedAt) {
            Instant firstByteAt = ttfbMs == null ? null : startedAt.plusMillis(ttfbMs);
            Instant completedAt = durationMs == null ? null : startedAt.plusMillis(durationMs);
            jdbc.update("""
                    INSERT INTO request_usage_records
                        (started_at, id, gateway_request_id, tenant_id, user_id, project_id, virtual_key_id,
                         provider_id, provider_product_id, credential_id, model_id, wire_protocol, streaming,
                         request_status, first_byte_at, completed_at, duration_ms, time_to_first_byte_ms, http_status)
                    VALUES (:startedAt, :id, :greq, :tenantId, :userId, :projectId, :keyId, :providerId, :productId,
                            :credentialId, :model, 'ANTHROPIC_MESSAGES', FALSE, :status, :firstByteAt, :completedAt,
                            :durationMs, :ttfbMs, 200)
                    """, new MapSqlParameterSource("startedAt", Timestamp.from(startedAt))
                    .addValue("id", UUID.randomUUID()).addValue("greq", gatewayRequestId).addValue("tenantId", tenantId)
                    .addValue("userId", userId).addValue("projectId", projectId).addValue("keyId", keyId)
                    .addValue("providerId", providerId).addValue("productId", productId)
                    .addValue("credentialId", credentialId).addValue("model", MODEL).addValue("status", requestStatus)
                    .addValue("firstByteAt", firstByteAt == null ? null : Timestamp.from(firstByteAt))
                    .addValue("completedAt", completedAt == null ? null : Timestamp.from(completedAt))
                    .addValue("durationMs", durationMs).addValue("ttfbMs", ttfbMs));
        }

        /**
         * Team "Alpha" with both fixture users as members (#634). Returns the team id.
         */
        UUID insertTeamForBothUsers() {
            UUID teamId = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO teams (id, tenant_id, name, status, version)
                    VALUES (:id, :tenantId, 'Alpha', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", teamId).addValue("tenantId", tenantId));
            for (UUID member : List.of(userId, otherUserId)) {
                jdbc.update("""
                        INSERT INTO team_memberships (tenant_id, team_id, user_id)
                        VALUES (:tenantId, :teamId, :userId)
                        """, new MapSqlParameterSource("tenantId", tenantId).addValue("teamId", teamId)
                        .addValue("userId", member));
            }
            return teamId;
        }

        /**
         * One cached response plus its hit events (#1200) — the hits half of
         * {@code groupBy=cache_level}. {@code meta_json} carries the cached response's
         * token usage, which is what each hit is valued against; the level lives on the
         * events, never on the entry.
         */
        void insertCacheHits(UUID keyId, long inputTokens, long outputTokens, int l1Hits, int l2Hits) {
            String keyHex = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "");
            String meta = "{\"usage\":{\"inputTokens\":" + inputTokens + ",\"outputTokens\":" + outputTokens + "}}";
            jdbc.update("""
                    INSERT INTO cache_entry
                        (id, tenant_id, cache_key, virtual_key_id, project_id, provider_product_id, model_id,
                         status_code, body, meta_json, hit_count_l1, hit_count_l2, created_at, updated_at)
                    VALUES (:id, :tenantId, decode(:keyHex, 'hex'), :keyId, :projectId, :productId, :model, 200,
                            decode('', 'hex'), CAST(:meta AS jsonb), :l1, :l2, now(), now())
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("keyHex", keyHex).addValue("keyId", keyId).addValue("projectId", projectId)
                            .addValue("productId", productId).addValue("model", MODEL).addValue("meta", meta)
                            .addValue("l1", l1Hits).addValue("l2", l2Hits));
            insertHitEvents(keyId, keyHex, "L1_HIT", l1Hits);
            insertHitEvents(keyId, keyHex, "L2_HIT", l2Hits);
        }

        private void insertHitEvents(UUID keyId, String keyHex, String level, int hits) {
            for (int i = 0; i < hits; i++) {
                jdbc.update("""
                        INSERT INTO cache_hit_event
                            (id, tenant_id, cache_key, virtual_key_id, project_id, provider_product_id, level,
                             occurred_at, gateway_request_id, created_at)
                        VALUES (:id, :tenantId, decode(:keyHex, 'hex'), :keyId, :projectId, :productId, :level,
                                now() - make_interval(secs => :offset), :greq, now())
                        """,
                        new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                                .addValue("keyHex", keyHex).addValue("keyId", keyId).addValue("projectId", projectId)
                                .addValue("productId", productId).addValue("level", level).addValue("offset", 2 + i)
                                .addValue("greq", UUID.randomUUID().toString()));
            }
        }

        /**
         * A cached response under a caller-chosen cache key (#1206). Unlike
         * {@link #insertCacheHits}, the key is not random, so a later call can hang
         * further hits off the same entry — which is what makes a key hit at both
         * levels expressible. {@code meta_json} carries the token usage each hit is
         * valued against; the level lives on the events, never on the entry.
         */
        void insertCacheEntry(UUID keyId, String keyHex, long inputTokens, long outputTokens) {
            jdbc.update("""
                    INSERT INTO cache_entry
                        (id, tenant_id, cache_key, virtual_key_id, project_id, provider_product_id, model_id,
                         status_code, body, meta_json)
                    VALUES (:id, :tenantId, decode(:keyHex, 'hex'), :keyId, :projectId, :productId, :model,
                            200, decode('00', 'hex'), CAST(:meta AS jsonb))
                    """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                    .addValue("keyHex", keyHex).addValue("keyId", keyId).addValue("projectId", projectId)
                    .addValue("productId", productId).addValue("model", MODEL).addValue("meta",
                            "{\"usage\":{\"inputTokens\":" + inputTokens + ",\"outputTokens\":" + outputTokens + "}}"));
        }

        /**
         * One served-from-cache event at {@code level}, deduplicated per (key, level,
         * second).
         */
        void insertCacheHit(UUID keyId, String keyHex, String level, Instant occurredAt, String greq) {
            jdbc.update("""
                    INSERT INTO cache_hit_event
                        (id, tenant_id, cache_key, virtual_key_id, project_id, provider_product_id, level,
                         occurred_at, gateway_request_id, created_at)
                    VALUES (:id, :tenantId, decode(:keyHex, 'hex'), :keyId, :projectId, :productId, :level,
                            :occurredAt, :greq, now())
                    """,
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", tenantId)
                            .addValue("keyHex", keyHex).addValue("keyId", keyId).addValue("projectId", projectId)
                            .addValue("productId", productId).addValue("level", level)
                            .addValue("occurredAt", Timestamp.from(occurredAt)).addValue("greq", greq));
        }
    }

    @Test
    @DisplayName("hourly crosses hours with users and projects in the caller's timezone (#634)")
    void hourlyCrossTabsUsersProjectsAndTimezone() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertOtherUsersKey();
        fx.insertSecondProject();
        fx.insertUsage(ownKey, "chatcmpl-h-1", 1_000L, 100L, MODEL, Instant.parse("2026-09-15T06:10:00Z"));
        fx.insertUsage(ownKey, "chatcmpl-h-2", 2_000L, 200L, MODEL, Instant.parse("2026-09-15T06:50:00Z"));
        fx.insertUsageOnProject(ownKey, fx.secondProjectId, "chatcmpl-h-3", 500L, 50L,
                Instant.parse("2026-09-15T07:05:00Z"));
        fx.insertUsage(fx.otherKeyId, "chatcmpl-h-4", 7_000L, 700L, MODEL, Instant.parse("2026-09-15T06:20:00Z"));

        // UTC+8: 06:10Z/06:20Z/06:50Z all fall into the 14:00 local hour (06:00Z
        // bucket).
        mockMvc.perform(get("/api/v1/admin/usage/hourly").cookie(adminSession).param("date", "2026-09-15")
                .param("tzOffsetMinutes", "480").param("dimension", "USER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.date").value("2026-09-15")).andExpect(jsonPath("$.days").value(1))
                .andExpect(jsonPath("$.dimension").value("USER")).andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[*].hourStart",
                        containsInAnyOrder("2026-09-15T06:00:00Z", "2026-09-15T06:00:00Z", "2026-09-15T07:00:00Z")))
                .andExpect(jsonPath("$.rows[*].dimensionLabel",
                        containsInAnyOrder("regular_user", "other_user", "regular_user")))
                .andExpect(jsonPath("$.rows[*].projectLabel",
                        containsInAnyOrder("Project One", "Project One", "Project Two")))
                .andExpect(jsonPath("$.rows[*].requests", containsInAnyOrder(2, 1, 1)))
                .andExpect(jsonPath("$.rows[*].totalTokens", containsInAnyOrder(3_300, 7_700, 550)));
    }

    @Test
    @DisplayName("hourly team dimension aggregates all members per hour (#634)")
    void hourlyTeamDimension() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertOtherUsersKey();
        fx.insertTeamForBothUsers();
        fx.insertUsage(ownKey, "chatcmpl-t-1", 1_000L, 100L, MODEL, Instant.parse("2026-09-15T06:10:00Z"));
        fx.insertUsage(fx.otherKeyId, "chatcmpl-t-2", 7_000L, 700L, MODEL, Instant.parse("2026-09-15T06:20:00Z"));
        fx.insertUsage(ownKey, "chatcmpl-t-3", 2_000L, 200L, MODEL, Instant.parse("2026-09-15T07:50:00Z"));

        mockMvc.perform(get("/api/v1/admin/usage/hourly").cookie(adminSession).param("date", "2026-09-15")
                .param("tzOffsetMinutes", "480").param("dimension", "TEAM")).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(2))
                .andExpect(jsonPath("$.rows[*].dimensionLabel", containsInAnyOrder("Alpha", "Alpha")))
                .andExpect(jsonPath("$.rows[*].requests", containsInAnyOrder(2, 1)))
                .andExpect(jsonPath("$.rows[*].totalTokens", containsInAnyOrder(8_800, 2_200)));
    }

    @Test
    @DisplayName("summary and records filter by teamId through the members' keys (#681)")
    void teamFilterScopesSummaryAndRecords() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertOtherUsersKey();
        UUID teamId = fx.insertTeamForBothUsers();
        fx.insertUsage(ownKey, "chatcmpl-tf-1", 1_000L, 100L);
        fx.insertUsage(fx.otherKeyId, "chatcmpl-tf-2", 7_000L, 700L);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "team").param("teamId", teamId.toString())
                .cookie(adminSession)).andExpect(status().isOk()).andExpect(jsonPath("$.groups.length()").value(1))
                .andExpect(jsonPath("$.groups[0].label").value("Alpha"))
                .andExpect(jsonPath("$.groups[0].requests.upstream").value(2))
                .andExpect(jsonPath("$.totals.tokens.input").value(8_000));
        // A team nobody belongs to narrows to nothing.
        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "team")
                .param("teamId", UUID.randomUUID().toString()).cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.groups.length()").value(0));
        mockMvc.perform(get("/api/v1/admin/usage/records").param("teamId", teamId.toString()).cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
        mockMvc.perform(
                get("/api/v1/admin/usage/records").param("teamId", UUID.randomUUID().toString()).cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    @DisplayName("hourly enforces admin-only access and parameter bounds (#634)")
    void hourlyValidationAndAccess() throws Exception {
        mockMvc.perform(get("/api/v1/admin/usage/hourly").cookie(userSession)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/usage/hourly").cookie(adminSession).param("days", "8"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DAYS_INVALID"));
        mockMvc.perform(get("/api/v1/admin/usage/hourly").cookie(adminSession).param("dimension", "BOGUS"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIMENSION_INVALID"));
    }

    static class BootstrapHelper {
        static final java.nio.file.Path SECRET_FILE;
        static final String SECRET = "test-bootstrap-secret-min-16chars";
        static {
            try {
                SECRET_FILE = java.nio.file.Files.createTempFile("bootstrap-secret", ".txt");
                java.nio.file.Files.writeString(SECRET_FILE, SECRET);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        static java.nio.file.Path secretFile() {
            return SECRET_FILE;
        }
        static String secret() {
            return SECRET;
        }
    }

    @Test
    @DisplayName("summary groups by consumer and by model (I15)")
    void summaryGroupsByUserAndModel() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertOtherUsersKey();
        fx.insertPrices();
        fx.insertUsage(ownKey, "chatcmpl-own-1", 1_000L, 500L);
        fx.insertUsage(fx.otherKeyId, "chatcmpl-other-1", 9_000L, 9_000L);
        fx.insertUsage(ownKey, "chatcmpl-own-2", 200L, 100L, OTHER_MODEL);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "USER").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[?(@.label=='regular_user')].tokens.input").value(contains(1_200)))
                .andExpect(jsonPath("$.groups[?(@.label=='other_user')].tokens.input").value(contains(9_000)));

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "MODEL").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[*].label", containsInAnyOrder(MODEL, OTHER_MODEL)))
                .andExpect(jsonPath("$.groups[?(@.label=='" + MODEL + "')].requests.upstream").value(contains(2)))
                .andExpect(
                        jsonPath("$.groups[?(@.label=='" + OTHER_MODEL + "')].requests.upstream").value(contains(1)));
    }

    @Test
    @DisplayName("summary groups by calendar month (I15)")
    void summaryGroupsByMonth() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        fx.insertUsage(ownKey, "chatcmpl-jul-1", 1_000L, 500L, MODEL, Instant.parse("2026-07-15T10:00:00Z"));
        fx.insertUsage(ownKey, "chatcmpl-aug-1", 2_000L, 1_000L, MODEL, Instant.parse("2026-08-15T10:00:00Z"));

        // Groups sort by label, so July precedes August.
        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "MONTH")
                .param("from", "2026-07-01T00:00:00Z").param("to", "2026-09-01T00:00:00Z").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[*].label", containsInAnyOrder("2026-07", "2026-08")))
                .andExpect(jsonPath("$.groups[0].label").value("2026-07"))
                .andExpect(jsonPath("$.groups[0].tokens.input").value(1_000))
                .andExpect(jsonPath("$.groups[1].tokens.input").value(2_000));
    }

    @Test
    @DisplayName("day buckets follow tzOffsetMinutes, and an out-of-range offset is rejected (#1050)")
    void dayBucketsFollowTheCallersOffset() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        // 2026-09-03 in UTC; 2026-09-04 00:30 at +08 — the row the console used to draw
        // a day early,
        // because the request log beside the chart prints local timestamps.
        fx.insertUsage(ownKey, "chatcmpl-tz-1", 1_000L, 500L, MODEL, Instant.parse("2026-09-03T16:30:00Z"));

        String from = "2026-09-01T00:00:00Z";
        String to = "2026-09-10T00:00:00Z";

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "DAY").param("from", from).param("to", to)
                .cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[*].label", contains("2026-09-03")));

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "DAY").param("tzOffsetMinutes", "480")
                .param("from", from).param("to", to).cookie(adminSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[*].label", contains("2026-09-04")));

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "DAY").param("tzOffsetMinutes", "1081")
                .param("from", from).param("to", to).cookie(adminSession)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TZ_OFFSET_INVALID"));
    }

    @Test
    @DisplayName("groupBy=session separates conversations from each other and from the unattributed rows")
    void sessionGroupingSeparatesConversationsAndUnattributedRows() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices(); // INPUT 1.00 / OUTPUT 2.00 per 1M tokens
        Instant t = Instant.now().minusSeconds(120);
        // sess-alpha: two calls (1.00 input + 1.00 output); sess-beta: one
        // (0.50 output); the null row: 2.00 input, no session header.
        fx.insertUsageWithSession(ownKey, "chatcmpl-sess-a1", 1_000_000L, 0L, "sess-alpha", t);
        fx.insertUsageWithSession(ownKey, "chatcmpl-sess-a2", 0L, 500_000L, "sess-alpha", t.plusSeconds(1));
        fx.insertUsageWithSession(ownKey, "chatcmpl-sess-b1", 0L, 250_000L, "sess-beta", t.plusSeconds(2));
        fx.insertUsageWithSession(ownKey, "chatcmpl-sess-none", 2_000_000L, 0L, null, t.plusSeconds(3));

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "session").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groupBy").value("session"))
                .andExpect(jsonPath("$.groups.length()").value(3))
                .andExpect(jsonPath("$.groups[*].label", containsInAnyOrder("sess-alpha", "sess-beta", "（无会话标识）")))
                .andExpect(jsonPath("$.groups[?(@.label=='sess-alpha')].requests.upstream").value(contains(2)));

        JsonNode groups = objectMapper.readTree(summaryBody("session")).path("groups");
        JsonNode alpha = groupByLabel(groups, "sess-alpha");
        Assertions.assertThat(alpha.path("cost").path("upstreamPaid").decimalValue()).as("sess-alpha cost")
                .isEqualByComparingTo("2.00");
        Assertions.assertThat(alpha.path("requests").path("upstream").asLong()).as("sess-alpha calls").isEqualTo(2);
        JsonNode beta = groupByLabel(groups, "sess-beta");
        Assertions.assertThat(beta.path("cost").path("upstreamPaid").decimalValue()).as("sess-beta cost")
                .isEqualByComparingTo("0.50");
        Assertions.assertThat(beta.path("requests").path("upstream").asLong()).as("sess-beta calls").isEqualTo(1);

        // The null session id is its own group, not folded into a named session.
        JsonNode unattributed = groupByLabel(groups, "（无会话标识）");
        Assertions.assertThat(unattributed.path("groupKey").asText()).as("missing-id group key").isEmpty();
        Assertions.assertThat(unattributed.path("requests").path("upstream").asLong()).as("missing-id calls")
                .isEqualTo(1);
        Assertions.assertThat(unattributed.path("tokens").path("input").asLong()).as("missing-id input tokens")
                .isEqualTo(2_000_000L);
        Assertions.assertThat(unattributed.path("cost").path("upstreamPaid").decimalValue()).as("missing-id cost")
                .isEqualByComparingTo("2.00");

        // Same facts, differently cut: the established dimensions must still
        // reconcile with the new one.
        JsonNode sessionTotals = objectMapper.readTree(summaryBody("session")).path("totals");
        for (String dimension : List.of("PROJECT", "USER", "MODEL")) {
            JsonNode totals = objectMapper.readTree(summaryBody(dimension)).path("totals");
            Assertions.assertThat(totals.path("requests").path("upstream").asLong()).as("%s requests", dimension)
                    .isEqualTo(sessionTotals.path("requests").path("upstream").asLong());
            Assertions.assertThat(totals.path("tokens").path("input").asLong()).as("%s input tokens", dimension)
                    .isEqualTo(sessionTotals.path("tokens").path("input").asLong());
            Assertions.assertThat(totals.path("cost").path("upstreamPaid").decimalValue()).as("%s cost", dimension)
                    .isEqualByComparingTo(sessionTotals.path("cost").path("upstreamPaid").decimalValue());
        }
    }

    @Test
    @DisplayName("groupBy=session keeps cache hits in their own fixed group — never in the unattributed usage group")
    void sessionGroupingKeepsCacheHitsInTheirOwnGroup() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        // One null-session forwarded call plus one cache entry hit at both levels:
        // both have no session attribution, but they are different groups. Folding
        // them together would either charge the hits to "（无会话标识）" or drop
        // the hit group, depending on row order.
        fx.insertUsageWithSession(ownKey, "chatcmpl-sess-none", 1_000_000L, 0L, null, Instant.now().minusSeconds(60));
        fx.insertCacheHits(ownKey, 1_000L, 500L, 1, 1);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "session").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groupBy").value("session"))
                .andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[*].label", containsInAnyOrder("（无会话标识）", "缓存命中")));

        JsonNode groups = objectMapper.readTree(summaryBody("session")).path("groups");
        JsonNode unattributed = groupByLabel(groups, "（无会话标识）");
        JsonNode cacheHit = groupByLabel(groups, "缓存命中");
        // The fixed group is not a session id — it carries the empty key and only
        // the hits, nothing from the null-session usage row.
        Assertions.assertThat(cacheHit.path("groupKey").asText()).as("hit group key").isEmpty();
        Assertions.assertThat(cacheHit.path("requests").path("upstream").asLong()).as("hit group forwarded calls")
                .isZero();
        Assertions.assertThat(cacheHit.path("requests").path("l1Hit").asLong()).as("hit group L1").isEqualTo(1);
        Assertions.assertThat(cacheHit.path("requests").path("l2Hit").asLong()).as("hit group L2").isEqualTo(1);
        Assertions.assertThat(cacheHit.path("cost").path("upstreamPaid").decimalValue()).as("hit group paid cost")
                .isEqualByComparingTo("0");
        // 2 hits x (1000 x 1.00 + 500 x 2.00) / 1e6 = 0.004.
        Assertions.assertThat(cacheHit.path("cost").path("savedByGatewayCache").decimalValue())
                .as("hit group saved cost").isEqualByComparingTo("0.004");
        Assertions.assertThat(unattributed.path("requests").path("upstream").asLong()).as("no-session calls")
                .isEqualTo(1);
        Assertions.assertThat(unattributed.path("requests").path("l1Hit").asLong())
                .as("the hit must not be charged to the no-session group").isZero();
        Assertions.assertThat(unattributed.path("requests").path("l2Hit").asLong())
                .as("the hit must not be charged to the no-session group").isZero();
        Assertions.assertThat(unattributed.path("cost").path("savedByGatewayCache").decimalValue())
                .as("the hit saving must not be charged to the no-session group").isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("#1200: groupBy=cache_level is served — each hit lands in its own L1/L2 group")
    void cacheLevelGroupingValuesEachHitOnce() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        // Two cached responses, one hit each: L1 on the first (1000/500 tokens),
        // L2 on the second (2000/1000). Before #1200 this request died on the hits
        // SQL: the GROUP BY carried a bare 'HIT' literal, which PostgreSQL rejects.
        fx.insertCacheHits(ownKey, 1_000L, 500L, 1, 0);
        fx.insertCacheHits(ownKey, 2_000L, 1_000L, 0, 1);

        MvcResult r = mockMvc
                .perform(get("/api/v1/admin/usage/summary").param("groupBy", "cache_level").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.groupBy").value("cache_level"))
                .andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[*].label", containsInAnyOrder("L1_HIT", "L2_HIT")))
                .andExpect(jsonPath("$.groups[?(@.label=='L1_HIT')].requests.l1Hit").value(contains(1)))
                .andExpect(jsonPath("$.groups[?(@.label=='L1_HIT')].requests.l2Hit").value(contains(0)))
                .andExpect(jsonPath("$.groups[?(@.label=='L2_HIT')].requests.l1Hit").value(contains(0)))
                .andExpect(jsonPath("$.groups[?(@.label=='L2_HIT')].requests.l2Hit").value(contains(1))).andReturn();
        JsonNode groups = objectMapper.readTree(r.getResponse().getContentAsString()).path("groups");
        // Exact, not approximate: 1000×1.00/1e6 + 500×2.00/1e6 and
        // 2000×1.00/1e6 + 1000×2.00/1e6.
        Assertions.assertThat(savedByGatewayCache(groups, "L1_HIT")).isEqualByComparingTo("0.002");
        Assertions.assertThat(savedByGatewayCache(groups, "L2_HIT")).isEqualByComparingTo("0.004");

        // The issue's own acceptance bar: the same fixture cut by PROJECT carries
        // the same totals — same source, differently cut.
        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "PROJECT").cookie(adminSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totals.requests.l1Hit").value(1))
                .andExpect(jsonPath("$.totals.requests.l2Hit").value(1))
                .andExpect(jsonPath("$.totals.cost.savedByGatewayCache").value(0.006));
    }

    @Test
    @DisplayName("#1200: the usage-event half of cache_level keeps grouping by the real cache_level column")
    void cacheLevelGroupingKeepsTheEventsSideUnchanged() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        // Forwarded call plus a cache hit: one request fills both halves of the
        // dimension. The usage_event half groups by ue.cache_level (the real
        // column, untouched by #1200); the cache-hit half folds L1/L2 in Java.
        fx.insertUsage(ownKey, "chatcmpl-up-1", 1_000L, 500L);
        fx.insertCacheHits(ownKey, 1_000L, 500L, 1, 0);

        mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", "cache_level").cookie(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[*].label", containsInAnyOrder("UPSTREAM", "L1_HIT")))
                .andExpect(jsonPath("$.groups[?(@.label=='UPSTREAM')].requests.upstream").value(contains(1)))
                .andExpect(jsonPath("$.groups[?(@.label=='UPSTREAM')].tokens.input").value(contains(1_000)))
                .andExpect(jsonPath("$.groups[?(@.label=='L1_HIT')].requests.l1Hit").value(contains(1)));
    }

    @Test
    @DisplayName("#1206: one cache key hit at both levels is valued once, not once per level")
    void cacheLevelGroupingDoesNotDoubleCountAKeyHitAtBothLevels() throws Exception {
        fx.insertCatalogAndGrant();
        UUID ownKey = fx.createOwnKey();
        fx.insertPrices();
        // A single cache key hit three times — twice from L1, once from L2 — which is
        // the ordinary shape: an L2 hit re-fills L1 on the way out, and
        // uq_cache_hit_event_dedup keys on (tenant, cache_key, level, occurred_at), so
        // both levels coexisting under one key is normal traffic rather than a corner
        // case. The #1200 fixture above cannot reach this: it mints a fresh cache key
        // per call, so no key there is ever hit at both levels and l1+l2 collapses to
        // whichever single level is present.
        String keyHex = "0102030405060708";
        Instant t = Instant.now().minusSeconds(60);
        fx.insertCacheEntry(ownKey, keyHex, 1_000L, 500L);
        fx.insertCacheHit(ownKey, keyHex, "L1_HIT", t, "greq-l1-1");
        fx.insertCacheHit(ownKey, keyHex, "L1_HIT", t.plusSeconds(1), "greq-l1-2");
        fx.insertCacheHit(ownKey, keyHex, "L2_HIT", t, "greq-l2-1");

        JsonNode cacheLevel = objectMapper.readTree(summaryBody("cache_level")).path("totals");
        JsonNode project = objectMapper.readTree(summaryBody("PROJECT")).path("totals");

        // 3 hits x (1000 x 1.00 + 500 x 2.00) / 1e6 = 0.006. The two L1 rows are worth
        // 0.004 and the single L2 row 0.002; before #1206 both rows replayed the whole
        // key's three hits and the totals came to 0.012 — double the same three facts
        // cut by PROJECT.
        Assertions.assertThat(project.path("cost").path("savedByGatewayCache").decimalValue())
                .as("the PROJECT cut is the reference reading of these three hits").isEqualByComparingTo("0.006");
        Assertions.assertThat(cacheLevel.path("cost").path("savedByGatewayCache").decimalValue())
                .as("CACHE_LEVEL totals disagree with PROJECT totals for the same hits")
                .isEqualByComparingTo(project.path("cost").path("savedByGatewayCache").decimalValue());
        // The per-level rows have to carry the level's own hit counts too, so the two
        // rows sum to the same three hits the PROJECT cut reports.
        JsonNode groups = objectMapper.readTree(summaryBody("cache_level")).path("groups");
        Assertions.assertThat(savedByGatewayCache(groups, "L1_HIT")).isEqualByComparingTo("0.004");
        Assertions.assertThat(savedByGatewayCache(groups, "L2_HIT")).isEqualByComparingTo("0.002");
        Assertions
                .assertThat(cacheLevel.path("requests").path("l1Hit").asLong()
                        + cacheLevel.path("requests").path("l2Hit").asLong())
                .as("the per-level rows must add up to the same hits").isEqualTo(3L);
    }

    private String summaryBody(String groupBy) throws Exception {
        return mockMvc.perform(get("/api/v1/admin/usage/summary").param("groupBy", groupBy).cookie(adminSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** One group of a summary body by its display label. */
    private static JsonNode groupByLabel(JsonNode groups, String label) {
        for (JsonNode group : groups) {
            if (label.equals(group.path("label").asText())) {
                return group;
            }
        }
        throw new AssertionError("missing group '" + label + "' in " + groups);
    }

    /**
     * Timestamps for the two cursor-walk tests: 60 rows one second apart, so ties
     * are impossible.
     */
    static final Instant CURSOR_WALK_BASE = Instant.parse("2026-06-01T00:00:00Z");

    private static String seedId(int index) {
        return String.format("ph76-seed-%03d", index);
    }

    private UUID seedCursorWalkRows() {
        fx.insertCatalogAndGrant();
        UUID key = fx.createOwnKey();
        for (int i = 0; i < 60; i++) {
            fx.insertUsage(key, seedId(i), 100L, 10L, MODEL, CURSOR_WALK_BASE.minusSeconds(i));
        }
        return key;
    }

    /**
     * The console's walk: page 1 with no cursor, then whatever {@code nextCursor}
     * came back, until it comes back null. {@code afterPage} runs once a page has
     * been read, so a test can mutate the window mid-walk.
     */
    private Walk walkRecords(UUID key, int size, IntConsumer afterPage) throws Exception {
        Instant from = CURSOR_WALK_BASE.minusSeconds(3_600);
        Instant to = CURSOR_WALK_BASE.plusSeconds(3_600);
        List<String> seenOrder = new ArrayList<>();
        Set<String> cursors = new LinkedHashSet<>();
        String before = null;
        String firstCursor = null;
        boolean sawCursorRoundTrip = false;
        long pages = 0;
        for (;;) {
            var request = get("/api/v1/admin/usage/records").param("from", from.toString()).param("to", to.toString())
                    .param("size", String.valueOf(size)).param("virtualKeyId", key.toString()).cookie(adminSession);
            if (before != null) {
                request = request.param("before", before);
                sawCursorRoundTrip = true;
            }
            MvcResult result = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
            JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            for (JsonNode item : body.path("items")) {
                seenOrder.add(item.path("providerRequestId").asText());
            }
            pages++;
            JsonNode next = body.get("nextCursor");
            String cursor = next == null || next.isNull() ? null : next.asText();
            if (pages == 1) {
                firstCursor = cursor;
            }
            afterPage.accept((int) pages);
            // A null cursor ends the walk; a cursor that repeats itself would loop forever.
            if (cursor == null || !cursors.add(cursor)) {
                break;
            }
            before = cursor;
        }
        Assertions.assertThat(pages).as("the walk must terminate well inside this bound").isLessThan(50);
        Set<String> dbIds = new TreeSet<>(
                jdbc.queryForList("SELECT provider_request_id FROM usage_event WHERE virtual_key_id = :keyId",
                        new MapSqlParameterSource("keyId", key), String.class));
        Set<String> seen = new LinkedHashSet<>(seenOrder);
        Set<String> missing = new TreeSet<>(dbIds);
        missing.removeAll(seen);
        Set<String> phantoms = new TreeSet<>(seen);
        phantoms.removeAll(dbIds);
        return new Walk(firstCursor, sawCursorRoundTrip, seenOrder, seen, dbIds, missing, phantoms);
    }

    private record Walk(String firstCursor, boolean sawCursorRoundTrip, List<String> seenOrder, Set<String> seen,
            Set<String> dbIds, Set<String> missing, Set<String> phantoms) {
    }

    /**
     * The cache-saving figure of the group with {@code label}, exact-comparable.
     */
    private static BigDecimal savedByGatewayCache(JsonNode groups, String label) {
        for (JsonNode group : groups) {
            if (label.equals(group.path("label").asText())) {
                return group.path("cost").path("savedByGatewayCache").decimalValue();
            }
        }
        throw new AssertionError("no group labelled " + label + " in " + groups);
    }
}
