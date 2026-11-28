package com.miqroera.miqrokey.controlplane.controller;

import com.miqroera.miqrokey.controlplane.dto.VirtualKeyRiskView;
import com.miqroera.miqrokey.controlplane.security.UserContext;
import com.miqroera.miqrokey.controlplane.service.AdminVirtualKeyRiskService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin Virtual Key risk inventory (api-contract §5.28): read-only view of the
 * tenant's ACTIVE keys that never expire, have not been used within the stale
 * window, or expire within 7 days. SYSTEM_ADMIN-only via the
 * {@code /api/v1/admin/**} deny-by-default path rule; no status-writing
 * operations exist on this surface and no key material is ever returned.
 */
@RestController
@RequestMapping("/api/v1/admin/virtual-keys")
public class AdminVirtualKeyRiskController {

    private final AdminVirtualKeyRiskService riskService;
    private final UserContext userContext;

    public AdminVirtualKeyRiskController(AdminVirtualKeyRiskService riskService, UserContext userContext) {
        this.riskService = riskService;
        this.userContext = userContext;
    }

    /**
     * {@code staleDays} defaults to 90 and accepts 1–365; anything else is
     * {@code 400 PARAM_INVALID}. Non-numeric values are rejected by the shared
     * query-parameter handler with the same code. The bounds are published in
     * the OpenAPI parameter schema via {@link Schema} only — not as bean
     * validation constraints, which Spring MVC would enforce with its own
     * {@code HandlerMethodValidationException} (a 500 here) before the service
     * could answer with the documented error shape.
     */
    @GetMapping("/risk")
    public VirtualKeyRiskView risk(@RequestParam(name = "staleDays", required = false) @Parameter(
            description = "STALE window in days (1-365); defaults to 90 when omitted.",
            schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "365")) Integer staleDays) {
        return riskService.inventory(userContext.getUser().tenantId(), staleDays);
    }
}
