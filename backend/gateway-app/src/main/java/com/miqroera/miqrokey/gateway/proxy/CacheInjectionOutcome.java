package com.miqroera.miqrokey.gateway.proxy;

/**
 * Outcome of one request's ADR-0023 breakpoint-injection decision.
 *
 * <p>
 * Only {@link #INJECTED} and {@link #SKIPPED} are recorded by
 * {@link CacheInjectionMetrics}: they describe requests on keys that opted in
 * ({@code BREAKPOINTS}) on {@code POST /v1/messages}. {@link #DISABLED} and
 * {@link #NOT_APPLICABLE} describe the untouched default path and are
 * deliberately not counted, so the metric stays at zero while no key opts in.
 * </p>
 */
public enum CacheInjectionOutcome {
    /** The key's policy is not {@code BREAKPOINTS}; the request is untouched. */
    DISABLED,
    /** The policy is enabled but the request is not {@code POST /v1/messages}. */
    NOT_APPLICABLE,
    /** At least one {@code cache_control} breakpoint was inserted. */
    INJECTED,
    /** Enabled, but nothing was inserted; the original bytes were forwarded. */
    SKIPPED
}
