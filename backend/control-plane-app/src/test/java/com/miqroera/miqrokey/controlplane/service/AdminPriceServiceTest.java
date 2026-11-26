package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.domain.model.ProviderProduct;
import com.miqroera.miqrokey.domain.repository.PriceSnapshotRepository;
import com.miqroera.miqrokey.domain.repository.ProviderProductRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import com.miqroera.miqrokey.domain.usage.PriceSnapshot;
import com.miqroera.miqrokey.domain.usage.PriceDimension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminPriceServiceTest {

    @Mock
    private PriceSnapshotRepository priceRepository;
    @Mock
    private ProviderProductRepository productRepository;
    @Mock
    private AuditService auditService;

    private AdminPriceService service;

    private static final UUID PRODUCT_ID = UUID.fromString("0190-0000-0000-0000-000000000020");
    private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID CREATOR_ID = UUID.fromString("0190-0000-0000-0000-000000000001");

    @BeforeEach
    void setUp() {
        service = new AdminPriceService(priceRepository, productRepository, auditService);
    }

    @Test
    void createsSnapshotForExistingProduct() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));
        when(priceRepository.insert(any(PriceSnapshot.class))).thenAnswer(inv -> {
            var s = inv.getArgument(0, PriceSnapshot.class);
            return new PriceSnapshot(UUID.fromString("0190-0000-0000-0000-000000000030"), s.providerProductId(),
                    s.modelId(), s.priceDimension(), s.currency(), s.priceUnit(), s.unitPrice(), s.effectiveFrom(),
                    s.source(), s.createdBy(), s.createdAt(), s.tierFromTokens(), s.tierToTokens());
        });

        var view = service.create(TENANT_ID, PRODUCT_ID, "claude-3-7-sonnet", "INPUT", "USD", new BigDecimal("3.0000"),
                "MANUAL", null, null, CREATOR_ID);

        assertThat(view.providerProductId()).isEqualTo(PRODUCT_ID);
        assertThat(view.modelId()).isEqualTo("claude-3-7-sonnet");
        assertThat(view.priceDimension()).isEqualTo("INPUT");
        assertThat(view.priceUnit()).isEqualTo(PriceSnapshot.PER_MILLION_TOKENS);
        assertThat(view.currency()).isEqualTo("USD");
        assertThat(view.unitPrice()).isEqualByComparingTo("3.0000");
        assertThat(view.source()).isEqualTo("MANUAL");
        assertThat(view.createdBy()).isEqualTo(CREATOR_ID);
        verify(priceRepository).insert(any(PriceSnapshot.class));
        verify(auditService).record(org.mockito.ArgumentMatchers.eq(TENANT_ID),
                org.mockito.ArgumentMatchers.eq(CREATOR_ID), org.mockito.ArgumentMatchers.eq("PRICE_CREATE"),
                org.mockito.ArgumentMatchers.eq("PRICE_SNAPSHOT"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void rejectsUnknownProduct() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "m", "INPUT", "CNY", BigDecimal.ONE, "MANUAL",
                null, null, CREATOR_ID)).isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).getCode())
                .isEqualTo("PRODUCT_NOT_FOUND");
    }

    @Test
    void rejectsUnknownPriceDimension() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));

        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "m", "REASONING", "CNY", BigDecimal.ONE,
                "MANUAL", null, null, CREATOR_ID)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("PARAM_INVALID");
    }

    @Test
    void passesTierBoundsThroughToTheSnapshotAndView() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));
        when(priceRepository.insert(any(PriceSnapshot.class))).thenAnswer(inv -> inv.getArgument(0));

        var view = service.create(TENANT_ID, PRODUCT_ID, "m", "INPUT", "CNY", BigDecimal.ONE, "MANUAL", 0L, 1_000L,
                CREATOR_ID);

        assertThat(view.tierFromTokens()).isEqualTo(0L);
        assertThat(view.tierToTokens()).isEqualTo(1_000L);
    }

    @Test
    void rejectsUpperBoundWithoutLowerBound() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));

        // "0..N" and "N..∞" are different price rules; guessing would band volume
        // with a rule the admin never stated.
        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "m", "INPUT", "CNY", BigDecimal.ONE, "MANUAL",
                null, 1_000L, CREATOR_ID)).isInstanceOf(ApiException.class).hasMessageContaining("tierFromTokens")
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("PARAM_INVALID");
    }

    @Test
    void rejectsNegativeLowerBound() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));

        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "m", "INPUT", "CNY", BigDecimal.ONE, "MANUAL",
                -1L, null, CREATOR_ID)).isInstanceOf(ApiException.class).extracting(e -> ((ApiException) e).getCode())
                .isEqualTo("PARAM_INVALID");
    }

    @Test
    void rejectsUpperBoundNotAboveLowerBound() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));

        // The band is [from, to), so to == from would price nothing.
        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "m", "INPUT", "CNY", BigDecimal.ONE, "MANUAL",
                1_000L, 1_000L, CREATOR_ID)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("PARAM_INVALID");
    }

    @Test
    void perCallDimensionsDerivePerCallUnit() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));
        when(priceRepository.insert(any(PriceSnapshot.class))).thenAnswer(inv -> inv.getArgument(0));

        for (String dimension : List.of("WEB_SEARCH_CALL", "WEB_FETCH_CALL")) {
            var view = service.create(TENANT_ID, PRODUCT_ID, "*", dimension, "CNY", BigDecimal.ONE, "MANUAL", null,
                    null, CREATOR_ID);

            assertThat(view.priceDimension()).isEqualTo(dimension);
            assertThat(view.priceUnit()).isEqualTo(PriceSnapshot.PER_CALL);
            assertThat(view.modelId()).isEqualTo("*");
        }
    }

    @Test
    void rejectsConcreteModelForPerCallDimension() {
        assertRejected("concrete-model", "WEB_SEARCH_CALL", "MANUAL", null, null, "modelId 必须是 '*'");
    }

    @Test
    void rejectsWildcardModelForTokenDimension() {
        assertRejected("*", "INPUT", "MANUAL", null, null, "modelId 不能为 '*'");
    }

    @Test
    void rejectsNonManualSourceForPerCallDimension() {
        assertRejected("*", "WEB_FETCH_CALL", "OFFICIAL", null, null, "只允许 source=MANUAL");
    }

    @Test
    void rejectsTierBoundsForPerCallDimension() {
        assertRejected("*", "WEB_SEARCH_CALL", "MANUAL", 0L, 1_000L, "平坦价");
    }

    @Test
    void rejectsUnknownSourceBeforeTheDatabaseCheck() {
        assertRejected("m", "INPUT", "BOGUS", null, null, "source 非法");
    }

    @Test
    void rejectsCurrencyMismatchWithinTheSameModel() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));
        when(priceRepository.findAllLatestAt(any(Instant.class)))
                .thenReturn(List.of(effective("m", PriceDimension.INPUT, "CNY")));

        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "m", "OUTPUT", "USD", BigDecimal.ONE, "MANUAL",
                null, null, CREATOR_ID)).isInstanceOf(ApiException.class).hasMessageContaining("USD")
                .hasMessageContaining("CNY").extracting(e -> ((ApiException) e).getCode()).isEqualTo("PARAM_INVALID");
    }

    @Test
    void rejectsConcreteRowWhoseCurrencyDiffersFromTheWildcardRow() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));
        when(priceRepository.findAllLatestAt(any(Instant.class)))
                .thenReturn(List.of(effectivePerCall("*", PriceDimension.WEB_FETCH_CALL, "USD")));

        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "m", "INPUT", "CNY", BigDecimal.ONE, "MANUAL",
                null, null, CREATOR_ID)).isInstanceOf(ApiException.class).hasMessageContaining("USD")
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("PARAM_INVALID");
    }

    @Test
    void rejectsWildcardRowWhoseCurrencyDiffersFromAConcreteRow() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));
        when(priceRepository.findAllLatestAt(any(Instant.class)))
                .thenReturn(List.of(effective("m", PriceDimension.INPUT, "CNY")));

        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, "*", "WEB_SEARCH_CALL", "USD", BigDecimal.ONE,
                "MANUAL", null, null, CREATOR_ID)).isInstanceOf(ApiException.class).hasMessageContaining("USD")
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("PARAM_INVALID");
    }

    @Test
    void allowsAConcreteRowWhenOnlyAnotherModelUsesAnotherCurrency() {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));
        when(priceRepository.findAllLatestAt(any(Instant.class)))
                .thenReturn(List.of(effective("other-model", PriceDimension.INPUT, "USD")));
        when(priceRepository.insert(any(PriceSnapshot.class))).thenAnswer(inv -> inv.getArgument(0));

        var view = service.create(TENANT_ID, PRODUCT_ID, "m", "INPUT", "CNY", BigDecimal.ONE, "MANUAL", null, null,
                CREATOR_ID);

        assertThat(view.currency()).isEqualTo("CNY");
    }

    private void assertRejected(String modelId, String dimension, String source, Long tierFrom, Long tierTo,
            String messagePart) {
        when(productRepository.findById(PRODUCT_ID)).thenReturn(Optional.of(product()));

        assertThatThrownBy(() -> service.create(TENANT_ID, PRODUCT_ID, modelId, dimension, "CNY", BigDecimal.ONE,
                source, tierFrom, tierTo, CREATOR_ID)).isInstanceOf(ApiException.class)
                .hasMessageContaining(messagePart).extracting(e -> ((ApiException) e).getCode())
                .isEqualTo("PARAM_INVALID");
    }

    private static PriceSnapshot effective(String modelId, PriceDimension dimension, String currency) {
        return new PriceSnapshot(UUID.randomUUID(), PRODUCT_ID, modelId, dimension, currency, BigDecimal.ONE,
                Instant.now().minusSeconds(60), "MANUAL", CREATOR_ID, Instant.now().minusSeconds(60));
    }

    private static PriceSnapshot effectivePerCall(String modelId, PriceDimension dimension, String currency) {
        return new PriceSnapshot(UUID.randomUUID(), PRODUCT_ID, modelId, dimension, currency, PriceSnapshot.PER_CALL,
                BigDecimal.ONE, Instant.now().minusSeconds(60), "MANUAL", CREATOR_ID, Instant.now().minusSeconds(60),
                null, null);
    }

    @Test
    void listsLatestSnapshots() {
        var snapshot = new PriceSnapshot(UUID.fromString("0190-0000-0000-0000-000000000030"), PRODUCT_ID, "m",
                PriceDimension.INPUT, "CNY", BigDecimal.ONE, Instant.now(), "MANUAL", CREATOR_ID, Instant.now());
        when(priceRepository.findAllLatestAt(any(Instant.class))).thenReturn(List.of(snapshot));

        var list = service.listLatest();

        assertThat(list).hasSize(1);
        assertThat(list.get(0).modelId()).isEqualTo("m");
    }

    private static ProviderProduct product() {
        return new ProviderProduct(PRODUCT_ID, UUID.randomUUID(), "deepseek-payg-api", "DeepSeek",
                com.miqroera.miqrokey.domain.model.BillingMode.PAYG, com.miqroera.miqrokey.domain.model.PlanScope.NONE,
                null, null, "[\"messages\"]", "[{\"url\":\"https://api.test.example\"}]", "bearer", "OFFICIAL_API",
                "OFFICIAL_API", com.miqroera.miqrokey.domain.model.BalanceAuthority.OFFICIAL_API,
                com.miqroera.miqrokey.domain.model.ImplementationStatus.IMPLEMENTED, "1", 0, Instant.now(),
                Instant.now());
    }
}
