package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.adapters.catalog.ProviderCatalog;
import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import com.miqroera.miqrokey.gateway.vkey.AuthContext;
import com.miqroera.miqrokey.gateway.vkey.ResolvedContext;
import com.miqroera.miqrokey.gateway.vkey.VirtualKeyResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for ADR-0032 dual-trust gating in {@link ModelsController}:
 * {@code TENANT_CUSTOM} products return an empty list when disabled (default)
 * or cross-tenant, and return authorized models only when enabled and owned by
 * the caller's tenant.
 */
@DisplayName("ModelsController ADR-0032 custom product gating")
class ModelsControllerCustomProductTest {

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID TENANT_B = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID PRODUCT_ID = UUID.randomUUID();
    private static final UUID KEY_ID = UUID.randomUUID();
    private static final UUID GRANT_ID = UUID.randomUUID();
    private static final UUID PROJECT_ID = UUID.randomUUID();
    private static final UUID CRED_ID = UUID.randomUUID();

    @Test
    void disabledByDefaultReturnsEmptyModelsForTenantCustom() {
        ModelsController controller = new ModelsController(resolverFor(TENANT_A, TENANT_A), new ObjectMapper(),
                ProviderCatalog.loadBuiltIn(), false);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/v1/models").build());

        controller.listModels(exchange).block();

        String body = exchange.getResponse().getBodyAsString().block();
        assertThat(body).contains("\"data\":[]");
    }

    @Test
    void enabledReturnsModelsOnlyForOwningTenant() {
        ModelsController ownerController = new ModelsController(resolverFor(TENANT_A, TENANT_A), new ObjectMapper(),
                ProviderCatalog.loadBuiltIn(), true);
        MockServerWebExchange ownerExchange = MockServerWebExchange
                .from(MockServerHttpRequest.get("/v1/models").build());
        ownerController.listModels(ownerExchange).block();
        assertThat(ownerExchange.getResponse().getBodyAsString().block()).contains("\"id\":\"qwen-custom\"");

        ModelsController crossTenantController = new ModelsController(resolverFor(TENANT_A, TENANT_B),
                new ObjectMapper(), ProviderCatalog.loadBuiltIn(), true);
        MockServerWebExchange crossExchange = MockServerWebExchange
                .from(MockServerHttpRequest.get("/v1/models").build());
        crossTenantController.listModels(crossExchange).block();
        assertThat(crossExchange.getResponse().getBodyAsString().block()).contains("\"data\":[]");
    }

    private static VirtualKeyResolver resolverFor(UUID ownerTenant, UUID callerTenant) {
        RouteSnapshot.KeyRecord key = new RouteSnapshot.KeyRecord(KEY_ID, callerTenant, UUID.randomUUID(), "pub",
                new byte[32], "DISABLED", "CUSTOM", GRANT_ID);
        RouteSnapshot.BindingRecord binding = new RouteSnapshot.BindingRecord(KEY_ID, PROJECT_ID, "proj", CRED_ID,
                PRODUCT_ID, GRANT_ID);
        RouteSnapshot snapshot = new RouteSnapshot(1L, Instant.EPOCH, Map.of("pub", key),
                Map.of(KEY_ID, Map.of("proj", binding)), Map.of(), Map.of(KEY_ID, Set.of("qwen-custom")),
                Map.of(GRANT_ID, Set.of("qwen-custom")), Map.of(PRODUCT_ID, Set.of("qwen-custom")),
                Map.of(PRODUCT_ID, "custom:vllm-lab"), Map.of(PRODUCT_ID, UUID.randomUUID()),
                Map.of(PRODUCT_ID, Set.of("OPENAI_COMPATIBLE")), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(PRODUCT_ID, ownerTenant));
        AuthContext ctx = new AuthContext(key, binding, Set.of("qwen-custom"), snapshot, ResolvedContext.of(binding));
        VirtualKeyResolver resolver = mock(VirtualKeyResolver.class);
        when(resolver.resolve(any())).thenReturn(ctx);
        return resolver;
    }
}
