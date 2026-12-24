package com.miqroera.miqrokey.controlplane.controller;

import com.miqroera.miqrokey.controlplane.dto.CreateCustomProductRequest;
import com.miqroera.miqrokey.controlplane.dto.ProviderCatalogCapabilitiesView;
import com.miqroera.miqrokey.controlplane.dto.UpdateCustomProductRequest;
import com.miqroera.miqrokey.controlplane.security.UserContext;
import com.miqroera.miqrokey.controlplane.service.AdminCustomProductService;
import com.miqroera.miqrokey.controlplane.service.AdminProviderService;
import com.miqroera.miqrokey.controlplane.service.AdminProviderService.ProductView;
import com.miqroera.miqrokey.domain.model.Provider;
import com.miqroera.miqrokey.domain.model.ProviderProduct;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Admin provider products (G5.3, api-contract §5, ADR-0032): lists
 * {@code OFFICIAL_SIGNED} baseline products plus the caller tenant's
 * {@code TENANT_CUSTOM} endpoints, and manages {@code TENANT_CUSTOM} entries
 * when {@code MIQROKEY_CATALOG_CUSTOM_PRODUCTS_ENABLED=true}.
 * SYSTEM_ADMIN-only.
 */
@RestController
@RequestMapping("/api/v1/admin/provider-products")
public class AdminProviderProductController {

    private final AdminProviderService providerService;
    private final AdminCustomProductService customProductService;
    private final UserContext userContext;

    public AdminProviderProductController(AdminProviderService providerService,
            AdminCustomProductService customProductService, UserContext userContext) {
        this.providerService = providerService;
        this.customProductService = customProductService;
        this.userContext = userContext;
    }

    @GetMapping
    public List<ProductView> list() {
        return providerService.listProducts(userContext.getUser().tenantId());
    }

    @GetMapping("/capabilities")
    public ProviderCatalogCapabilitiesView capabilities() {
        return customProductService.capabilities();
    }

    @GetMapping("/{productId}")
    public ProviderProduct get(@PathVariable UUID productId) {
        return providerService.product(userContext.getUser().tenantId(), productId);
    }

    @GetMapping("/providers")
    public List<Provider> providers() {
        return providerService.listProviders();
    }

    @PostMapping("/custom")
    @ResponseStatus(HttpStatus.CREATED)
    public ProviderProduct createCustom(@Valid @RequestBody CreateCustomProductRequest body,
            HttpServletRequest httpReq) {
        var admin = userContext.getUser();
        return customProductService.create(admin.tenantId(), admin.id(), body, requestId(httpReq));
    }

    @PatchMapping("/custom/{productId}")
    public ProviderProduct updateCustom(@PathVariable UUID productId,
            @Valid @RequestBody UpdateCustomProductRequest body, HttpServletRequest httpReq) {
        var admin = userContext.getUser();
        return customProductService.update(admin.tenantId(), admin.id(), productId, body, requestId(httpReq));
    }

    @PostMapping("/custom/{productId}/disable")
    public ProviderProduct disableCustom(@PathVariable UUID productId, HttpServletRequest httpReq) {
        var admin = userContext.getUser();
        return customProductService.setStatus(admin.tenantId(), admin.id(), productId, "DISABLED", requestId(httpReq));
    }

    @PostMapping("/custom/{productId}/enable")
    public ProviderProduct enableCustom(@PathVariable UUID productId, HttpServletRequest httpReq) {
        var admin = userContext.getUser();
        return customProductService.setStatus(admin.tenantId(), admin.id(), productId, "ACTIVE", requestId(httpReq));
    }

    private static String requestId(HttpServletRequest req) {
        String id = req.getHeader("X-Request-Id");
        return id != null && !id.isBlank() ? id : UUID.randomUUID().toString();
    }
}
