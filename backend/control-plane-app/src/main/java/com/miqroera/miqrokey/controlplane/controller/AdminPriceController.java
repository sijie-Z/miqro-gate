package com.miqroera.miqrokey.controlplane.controller;

import com.miqroera.miqrokey.controlplane.dto.PriceSnapshotView;
import com.miqroera.miqrokey.controlplane.security.UserContext;
import com.miqroera.miqrokey.controlplane.service.AdminPriceService;
import com.miqroera.miqrokey.controlplane.service.AdminPriceSyncService;
import com.miqroera.miqrokey.controlplane.service.AuditContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Admin unit-price catalog (api-contract §5.9): latest price per (product,
 * model, price dimension) and append-only price snapshots. SYSTEM_ADMIN-only
 * (RoleInterceptor deny-by-default).
 */
@RestController
@RequestMapping("/api/v1/admin/prices")
public class AdminPriceController {

    private final AdminPriceService priceService;
    private final AdminPriceSyncService priceSyncService;
    private final UserContext userContext;

    public AdminPriceController(AdminPriceService priceService, AdminPriceSyncService priceSyncService,
            UserContext userContext) {
        this.priceService = priceService;
        this.priceSyncService = priceSyncService;
        this.userContext = userContext;
    }

    @GetMapping
    public List<PriceSnapshotView> list() {
        return priceService.listLatest();
    }

    @PostMapping
    public ResponseEntity<PriceSnapshotView> create(@Valid @RequestBody PriceCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(priceService.create(userContext.getUser().tenantId(), body.providerProductId(), body.modelId(),
                        body.priceDimension(), body.currency(), body.unitPrice(), body.source(), body.tierFromTokens(),
                        body.tierToTokens(), userContext.getUser().id()));
    }

    /**
     * Pulls the current public price index and upserts snapshots for the catalog
     * models of every mapped PAYG product (issue #585). A fetch failure writes
     * nothing and answers 502 {@code PRICE_SYNC_FAILED}.
     */
    @PostMapping("/sync")
    public Map<String, Object> sync(HttpServletRequest httpReq) {
        var user = userContext.getUser();
        return priceSyncService.sync(user.tenantId(), user.id(), AuditContext.human(user.id(), requestId(httpReq)));
    }

    private static String requestId(HttpServletRequest request) {
        String header = request.getHeader("X-Request-Id");
        return header != null && !header.isBlank() ? header : UUID.randomUUID().toString();
    }

    /**
     * {@code priceDimension} is one of the six ADR-0028 dimensions; the service
     * derives {@code priceUnit} from it, so clients never send a unit (D1). A
     * per-call dimension requires {@code modelId="*"}, {@code source="MANUAL"} and
     * no tier band; a token dimension forbids {@code "*"}. The same validation also
     * enforces single-currency products (D6). Violations are
     * {@code 400 PARAM_INVALID} rather than database CHECK errors.
     *
     * <p>
     * {@code tierFromTokens} / {@code tierToTokens} (#1498) describe the volume
     * band this snapshot prices: lower bound inclusive, upper bound exclusive, a
     * null upper bound meaning "unbounded". Both null is a flat price — the shape
     * every pre-V79 row has. The band rules (lower bound required, non-negative,
     * upper strictly above lower) are enforced by the service, which owns the
     * {@code PARAM_INVALID} error shape used elsewhere on this endpoint.
     * </p>
     *
     * <p>
     * {@code unitPrice} accepts {@code 0} (ADR-0028 revision): a zero price is the
     * admin-confirmed fact "this item is free", not a missing price. Missing price
     * facts are represented by having no snapshot at all ({@code NULL} when read as
     * of an event), never by a zero. Negative values remain invalid; bean
     * validation rejects them before the service runs.
     * </p>
     */
    public record PriceCreateRequest(@NotNull UUID providerProductId, @NotBlank @Size(max = 200) String modelId,
            @NotBlank String priceDimension, @NotBlank @Size(max = 8) String currency,
            @NotNull @DecimalMin(value = "0", inclusive = true) BigDecimal unitPrice,
            @NotBlank @Size(max = 32) String source, Long tierFromTokens, Long tierToTokens) {
    }
}
