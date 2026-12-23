package com.miqroera.miqrokey.controlplane.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Request body for updating a {@code TENANT_CUSTOM} provider product
 * (ADR-0032). {@code productCode}, {@code trustTier}, and {@code tenantId} are
 * immutable.
 */
public record UpdateCustomProductRequest(@Size(max = 200) String displayName, @Size(max = 512) String baseUrl,
        List<String> supportedWireProtocols, String authSchemeType, @Size(max = 64) String authHeaderName,
        @NotNull Long version) {
}
