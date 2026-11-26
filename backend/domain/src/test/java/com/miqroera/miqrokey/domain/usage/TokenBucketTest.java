package com.miqroera.miqrokey.domain.usage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract tests for the protocol-agnostic usage observation bucket.
 */
@DisplayName("TokenBucket")
class TokenBucketTest {

    @Nested
    @DisplayName("Emptiness")
    class Emptiness {

        @Test
        @DisplayName("should be empty when no count is set")
        void shouldBeEmptyByDefault() {
            assertThat(TokenBucket.EMPTY.isEmpty()).isTrue();
        }

        @Test
        @DisplayName("should be non-empty when any count is set")
        void shouldBeNonEmptyWhenAnyCountSet() {
            assertThat(new TokenBucket(1L, null, null, null, null, null, null, null).isEmpty()).isFalse();
            assertThat(new TokenBucket(null, null, null, null, null, null, 1L, null).isEmpty()).isFalse();
        }

        @Test
        @DisplayName("should be non-empty when only the server-tool counter is set")
        void shouldBeNonEmptyWhenOnlyServerToolCallsSet() {
            assertThat(new TokenBucket(null, null, null, null, null, null, null, null, 2L).isEmpty()).isFalse();
        }
    }

    @Nested
    @DisplayName("Overlaying")
    class Overlaying {

        @Test
        @DisplayName("should let the later observation supersede every non-null field")
        void shouldSupersedeWithLaterValues() {
            // Provider counters are cumulative within one response (Anthropic
            // repeats input_tokens in message_start and message_delta); the last
            // frame is the total, so the two must never be added together.
            TokenBucket start = new TokenBucket(10L, 0L, 0L, 0L, 10L, 0L, 10L, 0L);
            TokenBucket delta = new TokenBucket(10L, 8L, 150L, 300L, 10L, 8L, 18L, 4L);
            TokenBucket latest = start.overlay(delta);
            assertThat(latest.inputTokens()).isEqualTo(10L);
            assertThat(latest.outputTokens()).isEqualTo(8L);
            assertThat(latest.cacheCreationInputTokens()).isEqualTo(150L);
            assertThat(latest.cacheReadInputTokens()).isEqualTo(300L);
            assertThat(latest.promptTokens()).isEqualTo(10L);
            assertThat(latest.completionTokens()).isEqualTo(8L);
            assertThat(latest.totalTokens()).isEqualTo(18L);
            assertThat(latest.reasoningTokens()).isEqualTo(4L);
        }

        @Test
        @DisplayName("should overlay the server-tool counter by replacement, never by summation")
        void shouldOverlayServerToolCallsByReplacement() {
            // Anthropic's server_tool_use counters are cumulative within one
            // response: frame 2 restates the total. Recording 1 + 3 = 4 would
            // invent one invocation.
            TokenBucket first = new TokenBucket(10L, 0L, null, null, null, null, null, null, 1L);
            TokenBucket second = new TokenBucket(10L, 8L, null, null, null, null, null, null, 3L);

            TokenBucket latest = first.overlay(second);

            assertThat(latest.serverToolCalls()).isEqualTo(3L);
            assertThat(first.serverToolCalls()).as("overlay is pure").isEqualTo(1L);
        }

        @Test
        @DisplayName("should keep an earlier server-tool count when the later frame does not carry it")
        void shouldKeepEarlierServerToolCallsWhenLaterFrameOmitsThem() {
            TokenBucket first = new TokenBucket(null, null, null, null, null, null, null, null, 2L);
            TokenBucket tokenOnly = new TokenBucket(10L, 5L, null, null, null, null, null, null);

            assertThat(first.overlay(tokenOnly).serverToolCalls()).isEqualTo(2L);
        }

        @Test
        @DisplayName("should not let a later literal zero erase an observed server-tool count")
        void shouldNotEraseServerToolCallsWithLaterZero() {
            TokenBucket first = new TokenBucket(null, null, null, null, null, null, null, null, 2L);
            TokenBucket placeholder = new TokenBucket(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);

            assertThat(first.overlay(placeholder).serverToolCalls()).isEqualTo(2L);
        }

        @Test
        @DisplayName("should not let a later literal zero erase a count already observed positive")
        void shouldNotErasePositiveCountWithLaterZero() {
            // A struct serialised with its type's default writes 0 for counters the
            // frame did not set. Anthropic's input_tokens excludes cache, so losing
            // cache_read this way drops those tokens from every rate bucket at once.
            TokenBucket start = new TokenBucket(5L, 0L, 150L, 300L, null, null, null, null);
            TokenBucket delta = new TokenBucket(5L, 12L, 0L, 0L, null, null, null, null);
            TokenBucket latest = start.overlay(delta);

            assertThat(latest.cacheCreationInputTokens()).as("0 must not erase 150").isEqualTo(150L);
            assertThat(latest.cacheReadInputTokens()).as("0 must not erase 300").isEqualTo(300L);
            assertThat(latest.outputTokens()).as("a genuine increase still applies").isEqualTo(12L);
        }

        @Test
        @DisplayName("should still record a zero when nothing positive was observed first")
        void shouldKeepZeroWhenNothingPositiveWasObserved() {
            // The common shape: message_start reports output_tokens 0 before any
            // output exists. The guard must not turn that into "absent".
            TokenBucket start = new TokenBucket(10L, 0L, null, null, null, null, null, null);
            TokenBucket delta = new TokenBucket(null, 8L, null, null, null, null, null, null);
            TokenBucket latest = start.overlay(delta);

            assertThat(latest.outputTokens()).isEqualTo(8L);
            assertThat(new TokenBucket(null, 0L, null, null, null, null, null, null).overlay(TokenBucket.EMPTY)
                    .outputTokens()).isEqualTo(0L);
        }

        @Test
        @DisplayName("an all-zero placeholder frame leaves accumulated totals untouched")
        void shouldIgnorePlaceholderZeroFrame() {
            TokenBucket accumulated = new TokenBucket(10L, 8L, 150L, 300L, 10L, 8L, 18L, 4L);
            TokenBucket placeholder = new TokenBucket(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);

            assertThat(accumulated.overlay(placeholder)).isEqualTo(accumulated);
        }

        @Test
        @DisplayName("should keep earlier fields the later observation does not carry")
        void shouldKeepFieldsAbsentFromLaterObservation() {
            TokenBucket partial = new TokenBucket(10L, null, null, null, null, null, null, null);
            TokenBucket other = new TokenBucket(null, 7L, null, null, null, null, null, null);
            TokenBucket latest = partial.overlay(other);
            assertThat(latest.inputTokens()).isEqualTo(10L);
            assertThat(latest.outputTokens()).isEqualTo(7L);
        }

        @Test
        @DisplayName("should be the identity for an empty other bucket")
        void shouldBeIdentityForEmpty() {
            TokenBucket a = new TokenBucket(10L, 5L, null, null, null, null, null, null);
            assertThat(a.overlay(TokenBucket.EMPTY)).isSameAs(a);
            assertThat(a.overlay(null)).isSameAs(a);
        }

        @Test
        @DisplayName("should not mutate the operands")
        void shouldNotMutateOperands() {
            TokenBucket a = new TokenBucket(1L, null, null, null, null, null, null, null);
            TokenBucket b = new TokenBucket(2L, null, null, null, null, null, null, null);
            a.overlay(b);
            assertThat(a.inputTokens()).isEqualTo(1L);
            assertThat(b.inputTokens()).isEqualTo(2L);
        }
    }

    @Nested
    @DisplayName("Per-kind server-tool counters (ADR-0028)")
    class PerKindServerToolCounters {

        @Test
        @DisplayName("is non-empty when only a per-kind counter is set")
        void nonEmptyWhenOnlyPerKindCounterSet() {
            assertThat(new TokenBucket(null, null, null, null, null, null, null, null, null, 1L, null).isEmpty())
                    .isFalse();
            assertThat(new TokenBucket(null, null, null, null, null, null, null, null, null, null, 1L).isEmpty())
                    .isFalse();
        }

        @Test
        @DisplayName("overlays each kind by replacement, never by summation")
        void overlaysPerKindByReplacement() {
            TokenBucket first = new TokenBucket(null, null, null, null, null, null, null, null, 4L, 1L, 3L);
            TokenBucket second = new TokenBucket(null, null, null, null, null, null, null, null, 8L, 2L, 5L);

            TokenBucket latest = first.overlay(second);

            assertThat(latest.serverToolCalls()).as("cumulative total, not 4 + 8").isEqualTo(8L);
            assertThat(latest.webSearchCalls()).as("cumulative, not 1 + 2").isEqualTo(2L);
            assertThat(latest.webFetchCalls()).as("cumulative, not 3 + 5").isEqualTo(5L);
        }

        @Test
        @DisplayName("a later literal zero does not erase a positive per-kind count")
        void laterZeroDoesNotErasePositiveKind() {
            TokenBucket observed = new TokenBucket(null, null, null, null, null, null, null, null, 3L, 3L, null);
            TokenBucket placeholder = new TokenBucket(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);

            TokenBucket latest = observed.overlay(placeholder);

            assertThat(latest.webSearchCalls()).isEqualTo(3L);
            assertThat(latest.serverToolCalls()).isEqualTo(3L);
        }

        @Test
        @DisplayName("a later frame that reports only one kind keeps the other kind")
        void laterFrameReportingOneKindKeepsTheOther() {
            TokenBucket first = new TokenBucket(null, null, null, null, null, null, null, null, 5L, 2L, 3L);
            TokenBucket second = new TokenBucket(null, null, null, null, null, null, null, null, 5L, 5L, null);

            TokenBucket latest = first.overlay(second);

            assertThat(latest.webSearchCalls()).isEqualTo(5L);
            assertThat(latest.webFetchCalls()).as("null leaves the earlier fact untouched").isEqualTo(3L);
        }

        @Test
        @DisplayName("includes the per-kind counters in value equality")
        void includesPerKindInEquality() {
            TokenBucket a = new TokenBucket(1L, 2L, null, null, null, null, null, null, 3L, 3L, 0L);
            TokenBucket b = new TokenBucket(1L, 2L, null, null, null, null, null, null, 3L, 3L, 0L);
            TokenBucket different = new TokenBucket(1L, 2L, null, null, null, null, null, null, 3L, 1L, 2L);

            assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
            assertThat(a).isNotEqualTo(different);
        }
    }

    @Nested
    @DisplayName("Value semantics")
    class ValueSemantics {

        @Test
        @DisplayName("should compare by content")
        void shouldCompareByContent() {
            TokenBucket a = new TokenBucket(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
            TokenBucket b = new TokenBucket(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
            assertThat(a).isEqualTo(b);
            assertThat(a.hashCode()).isEqualTo(b.hashCode());
        }

        @Test
        @DisplayName("should include the server-tool counter in value equality")
        void shouldIncludeServerToolCallsInEquality() {
            TokenBucket withCalls = new TokenBucket(1L, 2L, null, null, null, null, null, null, 3L);
            TokenBucket sameCalls = new TokenBucket(1L, 2L, null, null, null, null, null, null, 3L);
            TokenBucket unknownCalls = new TokenBucket(1L, 2L, null, null, null, null, null, null);

            assertThat(withCalls).isEqualTo(sameCalls);
            assertThat(withCalls.hashCode()).isEqualTo(sameCalls.hashCode());
            assertThat(withCalls).isNotEqualTo(unknownCalls);
        }

        @Test
        @DisplayName("should never expose content in toString")
        void shouldNotExposeContentInToString() {
            // The bucket only holds counts — nothing sensitive, but toString
            // must stay purely numeric.
            assertThat(new TokenBucket(1L, 2L, null, null, null, null, 3L, null).toString()).contains("input=1")
                    .contains("output=2").contains("total=3");
        }
    }
}
