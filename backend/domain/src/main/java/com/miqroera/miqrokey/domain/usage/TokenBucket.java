package com.miqroera.miqrokey.domain.usage;

import java.util.Objects;

/**
 * Immutable token usage observation (protocol-agnostic).
 *
 * <p>
 * Field semantics follow the detailed design document:
 * </p>
 * <ul>
 * <li>{@code inputTokens} / {@code outputTokens} — primary protocol fields
 * (Anthropic: input/output tokens; OpenAI: prompt/completion tokens).</li>
 * <li>{@code cacheCreationInputTokens} / {@code cacheReadInputTokens} —
 * Anthropic cache breakpoints.</li>
 * <li>{@code promptTokens} / {@code completionTokens} / {@code totalTokens} —
 * OpenAI chat usage (kept verbatim for cross-protocol reconciliation).</li>
 * <li>{@code reasoningTokens} — reasoning/thinking tokens (may overlap with
 * output tokens; kept verbatim, never double-counted by the gateway).</li>
 * <li>{@code serverToolCalls} — provider-side tool invocations (Anthropic
 * {@code usage.server_tool_use}, summed over its numeric counters). Kept for
 * observation and persistence only; it is intentionally not priced. It is also
 * the completeness witness for tool kinds the gateway does not recognise.</li>
 * <li>{@code webSearchCalls} / {@code webFetchCalls} — the same object's named
 * counters, kept individually (ADR-0028 D4) so different tool kinds can later be
 * priced differently. Each is {@code null} when that counter was not reported;
 * an object that reports only one kind leaves the other null.</li>
 * </ul>
 *
 * <p>
 * Only counts are retained — never prompt or completion content. A missing
 * provider counter is {@code null}, never {@code 0}: "not reported" and
 * "reported zero" are different facts.
 * </p>
 */
public record TokenBucket(Long inputTokens, Long outputTokens, Long cacheCreationInputTokens, Long cacheReadInputTokens,
        Long promptTokens, Long completionTokens, Long totalTokens, Long reasoningTokens, Long serverToolCalls,
        Long webSearchCalls, Long webFetchCalls) {

    public static final TokenBucket EMPTY = new TokenBucket(null, null, null, null, null, null, null, null, null, null,
            null);

    /**
     * Constructor without the per-kind server-tool counters. Callers that know only
     * the total (aggregations, cache metadata, fixtures) leave the split unknown,
     * which is exactly {@code null}.
     */
    public TokenBucket(Long inputTokens, Long outputTokens, Long cacheCreationInputTokens, Long cacheReadInputTokens,
            Long promptTokens, Long completionTokens, Long totalTokens, Long reasoningTokens, Long serverToolCalls) {
        this(inputTokens, outputTokens, cacheCreationInputTokens, cacheReadInputTokens, promptTokens, completionTokens,
                totalTokens, reasoningTokens, serverToolCalls, null, null);
    }

    /**
     * Constructor without any server-tool counter. Callers that know only token
     * counters leave the new facts unknown, which is exactly {@code null}.
     */
    public TokenBucket(Long inputTokens, Long outputTokens, Long cacheCreationInputTokens, Long cacheReadInputTokens,
            Long promptTokens, Long completionTokens, Long totalTokens, Long reasoningTokens) {
        this(inputTokens, outputTokens, cacheCreationInputTokens, cacheReadInputTokens, promptTokens, completionTokens,
                totalTokens, reasoningTokens, null, null, null);
    }

    public TokenBucket {
        // nullable-by-design: hit events and coalesced events carry no usage
    }

    public boolean isEmpty() {
        return inputTokens == null && outputTokens == null && cacheCreationInputTokens == null
                && cacheReadInputTokens == null && promptTokens == null && completionTokens == null
                && totalTokens == null && reasoningTokens == null && serverToolCalls == null
                && webSearchCalls == null && webFetchCalls == null;
    }

    /**
     * Overlays a later observation of the <em>same</em> response on top of this
     * one: every non-null field of {@code other} supersedes the field on the left,
     * nulls leave it untouched.
     *
     * <p>
     * Successive provider usage frames must never be summed. Provider counters are
     * cumulative within one response: Anthropic repeats the same
     * {@code input_tokens} (and cache counters) in {@code message_start} and
     * {@code message_delta}, and OpenAI-family final chunks restate the running
     * totals. Adding them double-counts every field the provider reports more than
     * once — the last frame is the authoritative total.
     * </p>
     */
    public TokenBucket overlay(TokenBucket other) {
        if (other == null || other.isEmpty()) {
            return this;
        }
        return new TokenBucket(coalesce(inputTokens, other.inputTokens), coalesce(outputTokens, other.outputTokens),
                coalesce(cacheCreationInputTokens, other.cacheCreationInputTokens),
                coalesce(cacheReadInputTokens, other.cacheReadInputTokens), coalesce(promptTokens, other.promptTokens),
                coalesce(completionTokens, other.completionTokens), coalesce(totalTokens, other.totalTokens),
                coalesce(reasoningTokens, other.reasoningTokens), coalesce(serverToolCalls, other.serverToolCalls),
                coalesce(webSearchCalls, other.webSearchCalls), coalesce(webFetchCalls, other.webFetchCalls));
    }

    /**
     * Later non-null value wins; {@code earlier} is kept when {@code later} is
     * null, or when {@code later} is a literal zero that would erase a positive
     * count already observed.
     *
     * <p>
     * Provider counters are cumulative within one response, so they never
     * <em>decrease</em>. A later frame carrying 0 for a counter we already saw
     * positive is therefore not a correction — it is a field the provider
     * serialised with its type's default. That happens in practice: a struct with
     * {@code cache_read_input_tokens: 0} in {@code message_delta} after
     * {@code message_start} reported 300 would otherwise erase all 300 cached
     * tokens, and since Anthropic's {@code input_tokens} excludes cache, those
     * tokens would vanish from every rate bucket at once.
     * </p>
     *
     * <p>
     * The guard is one-directional on purpose. A genuine 0 is still recorded when
     * nothing positive was observed first — the common case of
     * {@code message_start} reporting {@code output_tokens: 0} before any output
     * exists must keep working, and an all-zero placeholder frame leaves the
     * accumulated totals untouched.
     * </p>
     */
    private static Long coalesce(Long earlier, Long later) {
        if (later == null) {
            return earlier;
        }
        if (later == 0L && earlier != null && earlier > 0L) {
            return earlier;
        }
        return later;
    }

    @Override
    public String toString() {
        return "TokenBucket[input=" + inputTokens + ", output=" + outputTokens + ", cacheCreation="
                + cacheCreationInputTokens + ", cacheRead=" + cacheReadInputTokens + ", prompt=" + promptTokens
                + ", completion=" + completionTokens + ", total=" + totalTokens + ", reasoning=" + reasoningTokens
                + ", serverToolCalls=" + serverToolCalls + ", webSearchCalls=" + webSearchCalls + ", webFetchCalls="
                + webFetchCalls + "]";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o)
            return true;
        if (!(o instanceof TokenBucket that))
            return false;
        return Objects.equals(inputTokens, that.inputTokens) && Objects.equals(outputTokens, that.outputTokens)
                && Objects.equals(cacheCreationInputTokens, that.cacheCreationInputTokens)
                && Objects.equals(cacheReadInputTokens, that.cacheReadInputTokens)
                && Objects.equals(promptTokens, that.promptTokens)
                && Objects.equals(completionTokens, that.completionTokens)
                && Objects.equals(totalTokens, that.totalTokens)
                && Objects.equals(reasoningTokens, that.reasoningTokens)
                && Objects.equals(serverToolCalls, that.serverToolCalls)
                && Objects.equals(webSearchCalls, that.webSearchCalls)
                && Objects.equals(webFetchCalls, that.webFetchCalls);
    }

    @Override
    public int hashCode() {
        return Objects.hash(inputTokens, outputTokens, cacheCreationInputTokens, cacheReadInputTokens, promptTokens,
                completionTokens, totalTokens, reasoningTokens, serverToolCalls, webSearchCalls, webFetchCalls);
    }
}
