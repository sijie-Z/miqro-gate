package com.miqroera.miqrokey.gateway.proxy;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Metrics for ADR-0023 breakpoint injection: whether the gateway added
 * breakpoints ({@code injected}) or left an opted-in request untouched
 * ({@code skipped}).
 *
 * <p>
 * Zero-labelled by construction: the counters carry only the outcome, never a
 * key id, tenant, model or any request content (project rule: no prompt, code
 * or tool-body content in logs or metric labels). {@code DISABLED} and
 * {@code NOT_APPLICABLE} are not counted at all, so the series stays at zero
 * unless a key has opted in.
 * </p>
 */
@Component
public class CacheInjectionMetrics {

    private final Counter injected;
    private final Counter skipped;

    public CacheInjectionMetrics(MeterRegistry registry) {
        this.injected = Counter.builder("miqrokey_gateway_cache_injection_total").tag("outcome", "injected")
                .description("POST /v1/messages requests where cache breakpoints were injected (ADR-0023)")
                .register(registry);
        this.skipped = Counter.builder("miqrokey_gateway_cache_injection_total").tag("outcome", "skipped")
                .description("Opted-in POST /v1/messages requests forwarded untouched because injection was skipped")
                .register(registry);
    }

    /** Records one decision; disabled / not-applicable requests are ignored. */
    public void record(CacheInjectionOutcome outcome) {
        if (outcome == CacheInjectionOutcome.INJECTED) {
            injected.increment();
        } else if (outcome == CacheInjectionOutcome.SKIPPED) {
            skipped.increment();
        }
    }
}
