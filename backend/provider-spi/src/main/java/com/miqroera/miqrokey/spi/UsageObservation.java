package com.miqroera.miqrokey.spi;

/**
 * One usage record extracted by an adapter. Token counts follow the provider's
 * own accounting (they are stored verbatim, never re-derived), and
 * {@code cacheRead}/{@code cacheCreation} track the provider's prompt-cache
 * semantics separately from gateway-side caching.
 *
 * @param modelId
 *            provider model id
 * @param inputTokens
 *            input tokens (may be {@code null})
 * @param outputTokens
 *            output tokens (may be {@code null})
 * @param cacheReadInputTokens
 *            prompt-cache read tokens (may be {@code null})
 * @param cacheCreationInputTokens
 *            prompt-cache write tokens (may be {@code null})
 * @param providerRequestId
 *            provider request id (may be {@code null})
 * @param finishReason
 *            finish reason from the provider (may be {@code null})
 * @param error
 *            error detail; must be sanitized, never a full body (may be
 *            {@code null})
 * @param source
 *            provenance of this observation
 * @param confidence
 *            parse confidence 0..1 (may be {@code null})
 * @param serverToolCalls
 *            provider-side tool invocations (sum of the numeric counters under
 *            {@code usage.server_tool_use}); {@code null} when the provider did
 *            not report it. Observation only — never priced through this field.
 * @param webSearchCalls
 *            {@code usage.server_tool_use.web_search_requests}; {@code null}
 *            when that counter was not reported (distinct from a reported
 *            zero).
 * @param webFetchCalls
 *            {@code usage.server_tool_use.web_fetch_requests}; {@code null}
 *            when that counter was not reported (distinct from a reported
 *            zero).
 */
public record UsageObservation(String modelId, Long inputTokens, Long outputTokens, Long cacheReadInputTokens,
        Long cacheCreationInputTokens, String providerRequestId, String finishReason, String error, UsageSource source,
        Double confidence, Long serverToolCalls, Long webSearchCalls, Long webFetchCalls) {

    /**
     * Observation with the tool total but without per-kind counters ({@code null} =
     * unknown).
     */
    public UsageObservation(String modelId, Long inputTokens, Long outputTokens, Long cacheReadInputTokens,
            Long cacheCreationInputTokens, String providerRequestId, String finishReason, String error,
            UsageSource source, Double confidence, Long serverToolCalls) {
        this(modelId, inputTokens, outputTokens, cacheReadInputTokens, cacheCreationInputTokens, providerRequestId,
                finishReason, error, source, confidence, serverToolCalls, null, null);
    }

    /** Observation without provider-side tool counters ({@code null} = unknown). */
    public UsageObservation(String modelId, Long inputTokens, Long outputTokens, Long cacheReadInputTokens,
            Long cacheCreationInputTokens, String providerRequestId, String finishReason, String error,
            UsageSource source, Double confidence) {
        this(modelId, inputTokens, outputTokens, cacheReadInputTokens, cacheCreationInputTokens, providerRequestId,
                finishReason, error, source, confidence, null, null, null);
    }

    public UsageObservation {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId must not be blank");
        }
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }
    }
}
