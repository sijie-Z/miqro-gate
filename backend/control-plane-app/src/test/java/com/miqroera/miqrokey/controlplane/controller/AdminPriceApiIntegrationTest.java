package com.miqroera.miqrokey.controlplane.controller;

import com.miqroera.miqrokey.controlplane.AbstractControlPlaneIntegrationTest;
import com.miqroera.miqrokey.controlplane.dto.BootstrapRequest;
import com.miqroera.miqrokey.controlplane.dto.PasswordChangeRequest;
import com.miqroera.miqrokey.controlplane.controller.AdminProviderApiIntegrationTest.BootstrapHelper;
import jakarta.servlet.http.Cookie;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin unit-price APIs against real PostgreSQL (G7.2): snapshot create/list,
 * permission boundary and validation errors. Prices are global (not
 * tenant-scoped) but the endpoints stay SYSTEM_ADMIN-only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Tag("integration")
@DisplayName("Admin price API integration tests (PostgreSQL)")
class AdminPriceApiIntegrationTest {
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

    private Cookie sessionCookie;
    private Cookie csrfCookie;
    private String csrfToken;
    private final Fixture fx = new Fixture();

    @BeforeEach
    void setUp() throws Exception {
        fx.reset();
        MvcResult boot = mockMvc
                .perform(post("/api/v1/auth/bootstrap").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BootstrapRequest(BootstrapHelper.secret(),
                                "adm_" + UUID.randomUUID().toString().substring(0, 8), "Admin"))))
                .andExpect(status().isCreated()).andReturn();
        sessionCookie = cookie(boot, "MIQROKEY_SESSION");
        csrfCookie = cookie(boot, "MIQROKEY_CSRF");
        csrfToken = csrfCookie != null ? csrfCookie.getValue() : "";
        Map<?, ?> bootBody = objectMapper.readValue(boot.getResponse().getContentAsString(), Map.class);
        String tempPassword = (String) bootBody.get("temporaryPassword");
        mockMvc.perform(post("/api/v1/auth/password").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(new PasswordChangeRequest(tempPassword, "NewSecurePass1!"))))
                .andExpect(status().isOk());
    }

    @AfterEach
    void tearDown() {
        fx.reset();
    }

    @Test
    @DisplayName("anonymous requests are rejected")
    void anonymousRejected() throws Exception {
        mockMvc.perform(get("/api/v1/admin/prices")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("create then list returns the latest snapshot per triple")
    void createAndList() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(
                post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(),
                                "modelId", "test-model", "priceDimension", "INPUT", "currency", "CNY", "unitPrice",
                                "2.0000", "source", "MANUAL"))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.modelId").value("test-model"))
                .andExpect(jsonPath("$.priceDimension").value("INPUT")).andExpect(jsonPath("$.currency").value("CNY"));

        mockMvc.perform(get("/api/v1/admin/prices").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].modelId").value("test-model"))
                .andExpect(jsonPath("$[0].unitPrice").value(2.0000));
    }

    @Test
    @DisplayName("#1498: a tiered price round-trips its band through create and list")
    void tieredPriceRoundTrips() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "tier-model", "priceDimension", "INPUT", "currency", "CNY", "unitPrice", "1.5000", "source",
                        "MANUAL", "tierFromTokens", 0, "tierToTokens", 1_000_000))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.tierFromTokens").value(0))
                .andExpect(jsonPath("$.tierToTokens").value(1_000_000));

        mockMvc.perform(get("/api/v1/admin/prices").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].tierFromTokens").value(0))
                .andExpect(jsonPath("$[0].tierToTokens").value(1_000_000));
    }

    @Test
    @DisplayName("#1498: an open-ended band (no upper bound) round-trips as null")
    void openEndedBandRoundTrips() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "tier-model", "priceDimension", "INPUT", "currency", "CNY", "unitPrice", "1.0000", "source",
                        "MANUAL", "tierFromTokens", 1_000_000))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.tierFromTokens").value(1_000_000))
                .andExpect(jsonPath("$.tierToTokens").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    @DisplayName("#1498: an upper bound without a lower bound is rejected")
    void upperBoundWithoutLowerBoundIsRejected() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "tier-model", "priceDimension", "INPUT", "currency", "CNY", "unitPrice", "1.0000", "source",
                        "MANUAL", "tierToTokens", 1_000_000))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("#1498: an upper bound at or below the lower bound is rejected")
    void upperBoundNotAboveLowerBoundIsRejected() throws Exception {
        fx.insertProviderAndProduct();
        for (Map<String, Object> band : List.<Map<String, Object>>of(
                Map.of("tierFromTokens", 1_000_000, "tierToTokens", 1_000_000),
                Map.of("tierFromTokens", 1_000_000, "tierToTokens", 999_999))) {
            var body = new java.util.HashMap<String, Object>(
                    Map.of("providerProductId", fx.productId.toString(), "modelId", "tier-model", "priceDimension",
                            "INPUT", "currency", "CNY", "unitPrice", "1.0000", "source", "MANUAL"));
            body.putAll(band);
            mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                    .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                    .content(objectMapper.writeValueAsString(body))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
    }

    @Test
    @DisplayName("#1498: a negative lower bound is rejected")
    void negativeLowerBoundIsRejected() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "tier-model", "priceDimension", "INPUT", "currency", "CNY", "unitPrice", "1.0000", "source",
                        "MANUAL", "tierFromTokens", -1))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("a newer snapshot for the same triple supersedes the older one")
    void latestWins() throws Exception {
        fx.insertProviderAndProduct();
        for (String unitPrice : List.of("1.0000", "2.0000")) {
            mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                    .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                    .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(),
                            "modelId", "test-model", "priceDimension", "INPUT", "currency", "CNY", "unitPrice",
                            unitPrice, "source", "MANUAL"))))
                    .andExpect(status().isCreated());
        }

        mockMvc.perform(get("/api/v1/admin/prices").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].unitPrice").value(2.0000));
    }

    @Test
    @DisplayName("unknown product is rejected with 404")
    void unknownProduct() throws Exception {
        mockMvc.perform(
                post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(Map.of("providerProductId",
                                UUID.randomUUID().toString(), "modelId", "m", "priceDimension", "INPUT", "currency",
                                "CNY", "unitPrice", "1", "source", "MANUAL"))))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PRODUCT_NOT_FOUND"));
    }

    @Test
    @DisplayName("unknown price dimension is rejected with 400")
    void unknownPriceDimension() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "m", "priceDimension", "REASONING", "currency", "CNY", "unitPrice", "1", "source", "MANUAL"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("ADR-0028 D3: the removed tokenType field is rejected, not silently aliased")
    void legacyTokenTypeFieldIsRejected() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "m", "tokenType", "INPUT", "currency", "CNY", "unitPrice", "1", "source", "MANUAL"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("#1230: a quoted modelId is accepted and round-trips through the audit summary")
    void quotedModelIdIsAcceptedAndAudited() throws Exception {
        fx.insertProviderAndProduct();
        String modelId = "weird \"model\"";

        // The model id lands verbatim in the change_summary jsonb cast; a raw quote
        // used to make PostgreSQL reject it (22P02, surfaced as 409 RESOURCE_CONFLICT),
        // failing the request.
        mockMvc.perform(
                post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(),
                                "modelId", modelId, "priceDimension", "INPUT", "currency", "CNY", "unitPrice", "2.0000",
                                "source", "MANUAL"))))
                .andExpect(status().isCreated());

        JsonNode summary = objectMapper.readTree(latestSummary("PRICE_CREATE"));
        assertThat(summary.get("model").asText()).isEqualTo(modelId);
        assertThat(summary.get("priceDimension").asText()).isEqualTo("INPUT");
        assertThat(summary.get("tokenType")).isNull();
    }

    @Test
    @DisplayName("#1230: a crafted modelId cannot forge audit summary members")
    void craftedModelIdCannotForgeMembers() throws Exception {
        fx.insertProviderAndProduct();
        String modelId = "m\",\"forged\":\"z";

        mockMvc.perform(
                post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(),
                                "modelId", modelId, "priceDimension", "INPUT", "currency", "CNY", "unitPrice", "2.0000",
                                "source", "MANUAL"))))
                .andExpect(status().isCreated());

        JsonNode summary = objectMapper.readTree(latestSummary("PRICE_CREATE"));
        assertThat(summary.get("forged")).isNull();
        assertThat(summary.get("model").asText()).isEqualTo(modelId);
        assertThat(summary.size()).isEqualTo(3);
    }

    @Test
    @DisplayName("ADR-0028: all six price dimensions can be created through the admin API")
    void allSixDimensionsCanBeCreated() throws Exception {
        fx.insertProviderAndProduct();
        for (String dimension : List.of("INPUT", "OUTPUT", "CACHE_READ", "CACHE_CREATION")) {
            createPrice("six-model", dimension, "CNY", "1", "MANUAL").andExpect(status().isCreated())
                    .andExpect(jsonPath("$.priceDimension").value(dimension))
                    .andExpect(jsonPath("$.priceUnit").value("PER_MILLION_TOKENS"));
        }
        for (String dimension : List.of("WEB_SEARCH_CALL", "WEB_FETCH_CALL")) {
            mockMvc.perform(
                    post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                            .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                            .content(objectMapper.writeValueAsString(Map.of("providerProductId",
                                    fx.productId.toString(), "modelId", "*", "priceDimension", dimension, "currency",
                                    "CNY", "unitPrice", "1", "source", "MANUAL"))))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.priceDimension").value(dimension))
                    .andExpect(jsonPath("$.priceUnit").value("PER_CALL"));
        }

        mockMvc.perform(get("/api/v1/admin/prices").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(6));
    }

    @Test
    @DisplayName("ADR-0028: a per-call dimension creates a wildcard row with priceUnit=PER_CALL")
    void perCallDimensionCreatesWildcardRow() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(
                post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON).cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(),
                                "modelId", "*", "priceDimension", "WEB_SEARCH_CALL", "currency", "CNY", "unitPrice",
                                "0.5000", "source", "MANUAL"))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.priceDimension").value("WEB_SEARCH_CALL"))
                .andExpect(jsonPath("$.priceUnit").value("PER_CALL")).andExpect(jsonPath("$.modelId").value("*"));
    }

    @Test
    @DisplayName("ADR-0028 revision: unitPrice = 0 is explicit free and round-trips as a number")
    void zeroUnitPriceIsExplicitFree() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(
                        Map.of("providerProductId", fx.productId.toString(), "modelId", "*", "priceDimension",
                                "WEB_SEARCH_CALL", "currency", "CNY", "unitPrice", "0", "source", "MANUAL"))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.priceDimension").value("WEB_SEARCH_CALL"))
                .andExpect(jsonPath("$.priceUnit").value("PER_CALL")).andExpect(jsonPath("$.unitPrice").value(0.0));

        mockMvc.perform(get("/api/v1/admin/prices").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].unitPrice").value(0.0));

        BigDecimal stored = jdbc.queryForObject(
                "SELECT unit_price FROM price_snapshot WHERE provider_product_id = :productId",
                new MapSqlParameterSource("productId", fx.productId), BigDecimal.class);
        assertThat(stored).as("0 is a stored price fact, not a missing value").isNotNull().isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("ADR-0028 revision: a negative unitPrice is still rejected with 400")
    void negativeUnitPriceIsRejected() throws Exception {
        fx.insertProviderAndProduct();
        createPrice("*", "WEB_SEARCH_CALL", "CNY", "-1", "MANUAL").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        createPrice("test-model", "INPUT", "CNY", "-0.0001", "MANUAL").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(get("/api/v1/admin/prices").cookie(sessionCookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    @DisplayName("ADR-0028: a token dimension with the wildcard model is rejected with 400")
    void tokenDimensionRejectsWildcardModel() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "*", "priceDimension", "INPUT", "currency", "CNY", "unitPrice", "1", "source", "MANUAL"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("ADR-0028: a per-call dimension with a concrete model is rejected with 400")
    void perCallDimensionRejectsConcreteModel() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "concrete-model", "priceDimension", "WEB_SEARCH_CALL", "currency", "CNY", "unitPrice", "1",
                        "source", "MANUAL"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("ADR-0028: a per-call dimension only accepts source MANUAL")
    void perCallDimensionRejectsOfficialSource() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(
                        Map.of("providerProductId", fx.productId.toString(), "modelId", "*", "priceDimension",
                                "WEB_FETCH_CALL", "currency", "CNY", "unitPrice", "1", "source", "OFFICIAL"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("ADR-0028: a per-call dimension rejects tier bounds")
    void perCallDimensionRejectsTierBounds() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "*", "priceDimension", "WEB_FETCH_CALL", "currency", "CNY", "unitPrice", "1", "source",
                        "MANUAL", "tierFromTokens", 0))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("ADR-0028 D6: mixing currencies within one model is rejected")
    void mixedCurrencySameModelIsRejected() throws Exception {
        fx.insertProviderAndProduct();
        createPrice("test-model", "INPUT", "CNY", "1", "MANUAL").andExpect(status().isCreated());
        createPrice("test-model", "OUTPUT", "USD", "2", "MANUAL").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PARAM_INVALID"))
                .andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("USD")));
    }

    @Test
    @DisplayName("ADR-0028 D6: a new wildcard row must match the product's effective concrete currency")
    void wildcardRowMustMatchConcreteCurrency() throws Exception {
        fx.insertProviderAndProduct();
        createPrice("test-model", "INPUT", "CNY", "1", "MANUAL").andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(
                        Map.of("providerProductId", fx.productId.toString(), "modelId", "*", "priceDimension",
                                "WEB_SEARCH_CALL", "currency", "USD", "unitPrice", "1", "source", "MANUAL"))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("ADR-0028 D6: a new concrete row must match the product's effective wildcard currency")
    void concreteRowMustMatchWildcardCurrency() throws Exception {
        fx.insertProviderAndProduct();
        jdbc.update("""
                INSERT INTO price_snapshot
                    (id, provider_product_id, model_id, price_dimension, price_unit, currency, unit_price,
                     effective_from, source, created_at)
                VALUES (gen_random_uuid(), :productId, '*', 'WEB_FETCH_CALL', 'PER_CALL', 'USD', 0.1,
                        now() - interval '1 minute', 'MANUAL', now())
                """, new MapSqlParameterSource("productId", fx.productId));
        createPrice("test-model", "INPUT", "CNY", "1", "MANUAL").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PARAM_INVALID"));
    }

    @Test
    @DisplayName("ADR-0028 D1: a client-supplied priceUnit cannot override the derived unit")
    void clientSuppliedPriceUnitIsIgnored() throws Exception {
        fx.insertProviderAndProduct();
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(), "modelId",
                        "test-model", "priceDimension", "INPUT", "priceUnit", "PER_CALL", "currency", "CNY",
                        "unitPrice", "1", "source", "MANUAL"))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.priceUnit").value("PER_MILLION_TOKENS"));
    }

    @Test
    @DisplayName("ADR-0028 D6: a wildcard row is accepted when the product is already CNY")
    void wildcardRowSharesCnyCurrency() throws Exception {
        fx.insertProviderAndProduct();
        createPrice("test-model", "INPUT", "CNY", "1", "MANUAL").andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                .content(objectMapper.writeValueAsString(
                        Map.of("providerProductId", fx.productId.toString(), "modelId", "*", "priceDimension",
                                "WEB_SEARCH_CALL", "currency", "CNY", "unitPrice", "0.5", "source", "MANUAL"))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.priceUnit").value("PER_CALL"));
    }

    private org.springframework.test.web.servlet.ResultActions createPrice(String modelId, String dimension,
            String currency, String unitPrice, String source) throws Exception {
        return mockMvc
                .perform(post("/api/v1/admin/prices").contentType(MediaType.APPLICATION_JSON)
                        .cookie(sessionCookie, csrfCookie).header("X-CSRF-Token", csrfToken)
                        .content(objectMapper.writeValueAsString(Map.of("providerProductId", fx.productId.toString(),
                                "modelId", modelId, "priceDimension", dimension, "currency", currency, "unitPrice",
                                unitPrice, "source", source))));
    }

    private String latestSummary(String action) {
        return jdbc.queryForObject(
                "SELECT change_summary::text FROM admin_audit_events WHERE action = :action "
                        + "ORDER BY chain_position DESC LIMIT 1",
                new MapSqlParameterSource("action", action), String.class);
    }

    private static Cookie cookie(MvcResult result, String name) {
        return result.getResponse().getCookies() != null
                ? java.util.stream.Stream.of(result.getResponse().getCookies()).filter(c -> c.getName().equals(name))
                        .findFirst().orElse(null)
                : null;
    }

    private final class Fixture {
        final UUID providerId = UUID.randomUUID();
        final UUID productId = UUID.randomUUID();

        void reset() {
            for (String table : List.of("price_snapshot", "provider_products", "providers", "admin_audit_events",
                    "user_sessions", "users")) {
                try {
                    jdbc.update("DELETE FROM " + table, new MapSqlParameterSource());
                } catch (Exception ignored) {
                    // Ordering above is child-first for the canonical migration set.
                }
            }
        }

        void insertProviderAndProduct() {
            jdbc.update("""
                    INSERT INTO providers (id, slug, display_name, status, version)
                    VALUES (:id, 'test-provider', 'Test Provider', 'ACTIVE', 0)
                    """, new MapSqlParameterSource("id", providerId));
            jdbc.update("""
                    INSERT INTO provider_products
                        (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                         supported_wire_protocols, base_url_templates, auth_scheme, implementation_status,
                         balance_authority, version)
                    VALUES (:productId, :providerId, 'test-product', 'Test Product', 'PAYG', 'SINGLE_SHARED',
                            '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}',
                            'VERIFIED', 'OFFICIAL_API', 0)
                    """, new MapSqlParameterSource("productId", productId).addValue("providerId", providerId));
        }
    }
}
