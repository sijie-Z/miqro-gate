package com.miqroera.miqrokey.controlplane.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Request body for creating a {@code TENANT_CUSTOM} provider product
 * (ADR-0032).
 */
public record CreateCustomProductRequest(@NotBlank @Size(min = 8, max = 64) String productCode,
        @NotBlank @Size(max = 200) String displayName, @NotBlank @Size(max = 512) String baseUrl,
        @NotEmpty List<String> supportedWireProtocols, @NotBlank String authSchemeType,
        @Size(max = 64) String authHeaderName) {
}
