package com.miqroera.miqrokey.controlplane.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Self-service Virtual Key metadata update (api-contract §4, #582): rename and,
 * since ADR-0023, the request-side cache-injection policy. The key's bindings,
 * models and secret are immutable through this endpoint.
 *
 * <p>
 * {@code name} stays required, so the pre-ADR-0023 contract
 * ({@code {"name": "..."}}) is unchanged; {@code cacheInjectionPolicy} is an
 * optional additive field. A name-only body keeps the exact rename semantics;
 * including the policy toggles the per-key breakpoint switch in the same
 * request. Every change is audited ({@code VIRTUAL_KEY_RENAME} /
 * {@code VIRTUAL_KEY_CACHE_INJECTION_CHANGE}) and a switch change publishes a
 * route-snapshot refresh.
 * </p>
 */
public record UpdateVirtualKeyRequest(@NotBlank @Size(max = 200) String name,
        @Pattern(regexp = "OFF|BREAKPOINTS|BREAKPOINTS_1H|OPENAI_CACHE_KEY|FULL_1H") String cacheInjectionPolicy) {
}
