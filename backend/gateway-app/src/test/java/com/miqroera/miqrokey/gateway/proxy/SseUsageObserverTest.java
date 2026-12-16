package com.miqroera.miqrokey.gateway.proxy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.miqroera.miqrokey.domain.usage.TokenBucket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SseUsageObserver")
class SseUsageObserverTest {

    @Test
    @DisplayName("retains token counters without retaining or logging event content")
    void retainsOnlyUsageMetadata() {
        String secretContent = "SENSITIVE_MODEL_CONTENT_7e619";
        String sse = "data: {\"type\":\"message_delta\",\"delta\":{\"text\":\"" + secretContent
                + "\"},\"usage\":{\"input_tokens\":10,\"output_tokens\":5,"
                + "\"cache_creation_input_tokens\":150,\"cache_read_input_tokens\":300}}\r\n\r\n";
        Logger logger = (Logger) LoggerFactory.getLogger(SseUsageObserver.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            SseUsageObserver observer = new SseUsageObserver();
            var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
            observer.wrap(Flux.just(buffer)).blockLast();

            assertThat(observer.getObservations()).containsExactly(
                    new SseUsageObserver.UsageObservation(10L, 5L, 150L, 300L, null, null, null, null));
            assertThat(observer.getObservations().toString()).doesNotContain(secretContent);
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(message -> message.contains(secretContent));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("handles UTF-8 and multi-line data split at arbitrary byte boundaries")
    void handlesSplitUtf8AndMultiLineData() {
        byte[] bytes = ("data: {\"message\":{\"text\":\"世界\",\"usage\":{\n"
                + "data: \"input_tokens\":12,\"output_tokens\":7}}}\n\n").getBytes(StandardCharsets.UTF_8);
        SseUsageObserver observer = new SseUsageObserver();
        Flux<org.springframework.core.io.buffer.DataBuffer> chunks = Flux.range(0, bytes.length)
                .map(index -> new DefaultDataBufferFactory().wrap(new byte[]{bytes[index]}));

        observer.wrap(chunks).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(12L, 7L, null, null, null, null, null, null));
    }

    @Test
    @DisplayName("does not modify bytes or a non-zero read position")
    void doesNotModifyBuffers() {
        byte[] bytes = "prefix-data: {\"usage\":{\"input_tokens\":10}}\n\n".getBytes(StandardCharsets.UTF_8);
        var buffer = new DefaultDataBufferFactory().wrap(bytes);
        buffer.readPosition("prefix-".length());
        int expectedReadPosition = buffer.readPosition();
        SseUsageObserver observer = new SseUsageObserver();

        var observed = observer.wrap(Flux.just(buffer)).blockFirst();

        assertThat(observed).isSameAs(buffer);
        assertThat(observed.readPosition()).isEqualTo(expectedReadPosition);
        byte[] remaining = new byte[observed.readableByteCount()];
        observed.read(remaining);
        assertThat(remaining).isEqualTo("data: {\"usage\":{\"input_tokens\":10}}\n\n".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("bounds malformed events without changing the stream")
    void boundsMalformedEvents() {
        byte[] oversized = ("data: " + "x".repeat(65) + "\n\n").getBytes(StandardCharsets.UTF_8);
        var buffer = new DefaultDataBufferFactory().wrap(oversized);
        SseUsageObserver observer = new SseUsageObserver(new tools.jackson.databind.ObjectMapper(), 32);

        var observed = observer.wrap(Flux.just(buffer)).blockFirst();

        assertThat(observer.getObservations()).isEmpty();
        byte[] forwarded = new byte[observed.readableByteCount()];
        observed.read(forwarded);
        assertThat(forwarded).isEqualTo(oversized);
    }

    @Test
    @DisplayName("extracts Anthropic message_start usage from message.usage")
    void extractsAnthropicMessageUsage() {
        String sse = "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg01\",\"usage\":{\"input_tokens\":25,\"output_tokens\":0}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(25L, 0L, null, null, null, null, null, null));
    }

    @Test
    @DisplayName("extracts OpenAI Responses usage from response.usage")
    void extractsResponsesUsage() {
        String sse = "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp01\",\"usage\":{\"input_tokens\":30,\"output_tokens\":15,\"total_tokens\":45,\"output_tokens_details\":{\"reasoning_tokens\":10}}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(30L, 15L, null, null, null, null, 45L, 10L));
    }

    @Test
    @DisplayName("extracts OpenAI Chat usage with prompt/completion tokens")
    void extractsChatUsage() {
        String sse = "data: {\"id\":\"chatcmpl-01\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":8,\"total_tokens\":28}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(null, null, null, null, 20L, 8L, 28L, null));
    }

    @Test
    @DisplayName("extracts Chat reasoning tokens from completion_tokens_details")
    void extractsChatReasoningTokens() {
        String sse = "data: {\"id\":\"chatcmpl-02\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":80,\"total_tokens\":110,"
                + "\"completion_tokens_details\":{\"reasoning_tokens\":60}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(null, null, null, null, 30L, 80L, 110L, 60L));
    }

    @Test
    @DisplayName("keeps the LAST observation when the cap is exceeded, not the first N frames")
    void keepsTheNewestObservationWhenCapIsExceeded() {
        // Provider counters are cumulative within a response, so a stream of
        // growing frames must record its final totals. The previous behaviour
        // stopped observing at the cap, which pinned the recorded value to frame
        // #cap and under-counted every longer stream.
        SseUsageObserver observer = new SseUsageObserver(new tools.jackson.databind.ObjectMapper(),
                SseUsageObserver.DEFAULT_MAX_EVENT_BYTES, 3);
        StringBuilder stream = new StringBuilder();
        for (int i = 1; i <= 11; i++) {
            stream.append("data: {\"usage\":{\"input_tokens\":1,\"output_tokens\":" + i + "}}\r\n\r\n");
        }
        var buffer = new DefaultDataBufferFactory().wrap(stream.toString().getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        SseUsageObserver.UsageObservation latest = observer.getObservations()
                .get(observer.getObservations().size() - 1);
        assertThat(latest.outputTokens()).as("frame 11's cumulative total, not frame 3's").isEqualTo(11L);
    }

    @Test
    @DisplayName("parses usage from the retained tail of a body too large to keep")
    void parsesUsageFromATruncatedTail() {
        // An oversized non-streaming body is cut mid-value, so it is not a JSON
        // document. usage sits at the end, which is exactly what the tail keeps.
        byte[] tail = (",\"content\":\"...\",\"usage\":{\"input_tokens\":120,\"output_tokens\":340,"
                + "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":900}}")
                .getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageTail(new tools.jackson.databind.ObjectMapper(), tail);

        assertThat(bucket.inputTokens()).isEqualTo(120L);
        assertThat(bucket.outputTokens()).isEqualTo(340L);
        assertThat(bucket.cacheReadInputTokens()).isEqualTo(900L);
    }

    @Test
    @DisplayName("a usage object cut by the window yields nothing rather than a wrong partial count")
    void refusesATruncatedUsageObject() {
        // A half-object would parse as "output_tokens absent" = the provider never
        // billed output. That is a wrong number, not a gap, so it must be refused.
        byte[] tail = ",\"usage\":{\"input_tokens\":120,\"output_tokens\":".getBytes(StandardCharsets.UTF_8);

        assertThat(SseUsageObserver.parseUsageTail(new tools.jackson.databind.ObjectMapper(), tail))
                .isEqualTo(TokenBucket.EMPTY);
    }

    @Test
    @DisplayName("ignores braces inside strings when locating the usage object")
    void findsObjectBoundaryWithBracesInStrings() {
        byte[] tail = ("\"note\":\"a } brace and a \\\" quote\",\"usage\":{\"input_tokens\":7,"
                + "\"output_tokens\":9}}").getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageTail(new tools.jackson.databind.ObjectMapper(), tail);

        assertThat(bucket.inputTokens()).isEqualTo(7L);
        assertThat(bucket.outputTokens()).isEqualTo(9L);
    }

    @Test
    @DisplayName("a tail with no usage object yields nothing")
    void noUsageKeyInTailYieldsNothing() {
        byte[] tail = "\"content\":\"all text, no counters\"}".getBytes(StandardCharsets.UTF_8);

        assertThat(SseUsageObserver.parseUsageTail(new tools.jackson.databind.ObjectMapper(), tail))
                .isEqualTo(TokenBucket.EMPTY);
    }

    @Test
    @DisplayName("extracts server tool calls from Anthropic usage.server_tool_use")
    void extractsServerToolCalls() {
        String sse = "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5,"
                + "\"server_tool_use\":{\"web_search_requests\":2}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations()).containsExactly(
                new SseUsageObserver.UsageObservation(10L, 5L, null, null, null, null, null, null, 2L, 2L, null));
    }

    @Test
    @DisplayName("sums every numeric server_tool_use counter and ignores non-numeric entries")
    void sumsNumericServerToolCounters() throws Exception {
        // Anthropic currently reports web_search_requests; web_fetch_requests is
        // a likely future sibling. The persisted fact is "total invocations", so
        // all numeric counters are summed and non-numeric metadata is ignored.
        byte[] json = ("{\"usage\":{\"input_tokens\":10,\"server_tool_use\":{"
                + "\"web_search_requests\":2,\"web_fetch_requests\":5,\"note\":\"ignored\"}}}")
                .getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.serverToolCalls()).isEqualTo(7L);
    }

    @Test
    @DisplayName("an unreported server_tool_use stays null, not zero")
    void missingServerToolUseStaysNull() throws Exception {
        byte[] json = "{\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}".getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.serverToolCalls()).as("not reported is not the same fact as reported zero").isNull();
    }

    @Test
    @DisplayName("keeps the last cumulative server-tool frame instead of summing frames")
    void keepsLastCumulativeServerToolFrame() {
        // Anthropic's server_tool_use counters are cumulative within one response.
        // The last frame is the authoritative total; adding the frames would
        // record 1 + 3 = 4 invocations for a response that made 3.
        String sse = "data: {\"usage\":{\"server_tool_use\":{\"web_search_requests\":1}}}\r\n\r\n"
                + "data: {\"usage\":{\"server_tool_use\":{\"web_search_requests\":3}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations()).extracting(SseUsageObserver.UsageObservation::serverToolCalls)
                .containsExactly(1L, 3L);
        TokenBucket merged = TokenBucket.EMPTY;
        for (SseUsageObserver.UsageObservation obs : observer.getObservations()) {
            merged = merged.overlay(new TokenBucket(obs.inputTokens(), obs.outputTokens(),
                    obs.cacheCreationInputTokens(), obs.cacheReadInputTokens(), obs.promptTokens(),
                    obs.completionTokens(), obs.totalTokens(), obs.reasoningTokens(), obs.serverToolCalls()));
        }
        assertThat(merged.serverToolCalls()).as("cumulative total, not 1 + 3").isEqualTo(3L);
    }

    @Test
    @DisplayName("keeps an unreported per-kind counter null instead of zero")
    void keepsUnreportedPerKindCounterNull() throws Exception {
        // ADR-0028 D4: the object exists but reports only web_search_requests.
        // web_fetch_calls must be NULL (not reported), never 0 (reported zero).
        byte[] json = "{\"usage\":{\"server_tool_use\":{\"web_search_requests\":1}}}".getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.webSearchCalls()).isEqualTo(1L);
        assertThat(bucket.webFetchCalls()).as("a missing kind is not a reported zero").isNull();
        assertThat(bucket.serverToolCalls()).isEqualTo(1L);
    }

    @Test
    @DisplayName("keeps both per-kind counters separately while the total is their sum")
    void keepsBothPerKindCounters() throws Exception {
        byte[] json = ("{\"usage\":{\"server_tool_use\":{" + "\"web_search_requests\":1,\"web_fetch_requests\":3}}}")
                .getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.webSearchCalls()).isEqualTo(1L);
        assertThat(bucket.webFetchCalls()).isEqualTo(3L);
        assertThat(bucket.serverToolCalls()).isEqualTo(4L);
    }

    @Test
    @DisplayName("an explicitly reported zero per-kind counter stays zero")
    void explicitZeroPerKindCounterStaysZero() throws Exception {
        // ADR-0028 D4: 0 = the provider explicitly reported zero invocations;
        // NULL = the provider did not report the counter at all.
        byte[] json = "{\"usage\":{\"server_tool_use\":{\"web_search_requests\":0}}}".getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.webSearchCalls()).isZero();
        assertThat(bucket.webFetchCalls()).isNull();
        assertThat(bucket.serverToolCalls()).isZero();
    }

    @Test
    @DisplayName("a missing server_tool_use leaves both per-kind counters null")
    void missingServerToolUseLeavesPerKindCountersNull() throws Exception {
        byte[] json = "{\"usage\":{\"input_tokens\":10}}".getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.webSearchCalls()).isNull();
        assertThat(bucket.webFetchCalls()).isNull();
    }

    @Test
    @DisplayName("multi-frame per-kind counters take the last cumulative frame, not a sum")
    void perKindCountersTakeLastFrame() {
        String sse = "data: {\"usage\":{\"server_tool_use\":{\"web_search_requests\":1,"
                + "\"web_fetch_requests\":2}}}\r\n\r\n"
                + "data: {\"usage\":{\"server_tool_use\":{\"web_search_requests\":3,"
                + "\"web_fetch_requests\":5}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        TokenBucket merged = TokenBucket.EMPTY;
        for (SseUsageObserver.UsageObservation obs : observer.getObservations()) {
            merged = merged
                    .overlay(new TokenBucket(obs.inputTokens(), obs.outputTokens(), obs.cacheCreationInputTokens(),
                            obs.cacheReadInputTokens(), obs.promptTokens(), obs.completionTokens(), obs.totalTokens(),
                            obs.reasoningTokens(), obs.serverToolCalls(), obs.webSearchCalls(), obs.webFetchCalls()));
        }

        assertThat(merged.webSearchCalls()).as("cumulative 3, not 1 + 3").isEqualTo(3L);
        assertThat(merged.webFetchCalls()).as("cumulative 5, not 2 + 5").isEqualTo(5L);
        assertThat(merged.serverToolCalls()).isEqualTo(8L);
    }

    @Test
    @DisplayName("a stream that ends without a trailing blank line still yields its usage")
    void flushesThePendingEventWhenTheStreamEnds() {
        // Some providers close the response right after the final data: line.
        // Without a terminal flush that event is never dispatched and its usage is
        // silently lost (usageMissing=true).
        String sse = "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":10,\"output_tokens\":8}}";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations()).hasSize(1);
        assertThat(observer.getObservations().get(0).outputTokens()).isEqualTo(8L);
    }

    @Test
    @DisplayName("a stream whose final line is unterminated still yields its usage")
    void flushesAnUnterminatedFinalLine() {
        String sse = "data: {\"usage\":{\"input_tokens\":5,\"output_tokens\":7}}";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations()).hasSize(1);
        assertThat(observer.getObservations().get(0).inputTokens()).isEqualTo(5L);
    }

    @Test
    @DisplayName("flushing a completed stream does not duplicate the last event")
    void flushDoesNotDuplicateACompletedEvent() {
        String sse = "data: {\"usage\":{\"input_tokens\":3,\"output_tokens\":4}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations()).hasSize(1);
    }

    @Test
    @DisplayName("prefers output_tokens_details over completion_tokens_details when both present")
    void prefersOutputTokensDetailsWhenBothPresent() {
        String sse = "data: {\"usage\":{\"input_tokens\":10,\"output_tokens\":5,"
                + "\"output_tokens_details\":{\"reasoning_tokens\":99},"
                + "\"completion_tokens_details\":{\"reasoning_tokens\":1}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations()).hasSize(1);
        assertThat(observer.getObservations().get(0).reasoningTokens()).isEqualTo(99L);
    }

    @Test
    @DisplayName("maps DeepSeek flat cache-hit tokens to read and normalises prompt to the miss remainder (#767)")
    void mapsDeepSeekCacheFields() {
        String sse = "data: {\"id\":\"chatcmpl-ds01\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"total_tokens\":120,"
                + "\"prompt_cache_hit_tokens\":80,\"prompt_cache_miss_tokens\":20}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        // miss stays inside the (normalised) prompt count: it is billed at the
        // plain input rate, NOT as a cache write (#767).
        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(null, null, null, 80L, 20L, 20L, 120L, null));
    }

    @Test
    @DisplayName("maps the OpenAI Chat nested cached_tokens path and normalises the prompt (#767)")
    void mapsOpenAiChatNestedCachedTokens() {
        String sse = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"total_tokens\":120,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":80}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(null, null, null, 80L, 20L, 20L, 120L, null));
    }

    @Test
    @DisplayName("maps the OpenAI Responses nested cached_tokens path against input_tokens (#767)")
    void mapsOpenAiResponsesNestedCachedTokens() {
        String sse = "data: {\"usage\":{\"input_tokens\":100,\"output_tokens\":20,"
                + "\"input_tokens_details\":{\"cached_tokens\":80}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(20L, 20L, null, 80L, null, null, null, null));
    }

    @Test
    @DisplayName("maps nested cache_write_tokens to cache creation (#767)")
    void mapsNestedCacheWriteTokens() {
        String sse = "data: {\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,"
                + "\"prompt_tokens_details\":{\"cache_write_tokens\":7}}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(null, null, 7L, null, 100L, 20L, null, null));
    }

    @Test
    @DisplayName("a miss-only report keeps the prompt count and maps no cache counters (#767)")
    void missWithoutHitStaysPlainInput() {
        String sse = "data: {\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,"
                + "\"prompt_cache_miss_tokens\":20}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(null, null, null, null, 100L, 20L, null, null));
    }

    @Test
    @DisplayName("prefers standard cache names over DeepSeek-specific ones when both present")
    void prefersStandardCacheNamesWhenBothPresent() {
        String sse = "data: {\"usage\":{\"input_tokens\":10,\"output_tokens\":5,"
                + "\"cache_creation_input_tokens\":30,\"cache_read_input_tokens\":40,"
                + "\"prompt_cache_hit_tokens\":999,\"prompt_cache_miss_tokens\":999}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations())
                .containsExactly(new SseUsageObserver.UsageObservation(10L, 5L, 30L, 40L, null, null, null, null));
    }

    @Test
    @DisplayName("maps Gemini usageMetadata onto the shared bucket (ADR-0030 D6)")
    void mapsGeminiUsageMetadata() throws Exception {
        // A complete non-streaming generateContent response. cachedContentTokenCount
        // is a subset of promptTokenCount in Gemini, so the provider's total is
        // prompt + candidates + thoughts + toolUse = 100 + 40 + 15 + 7 = 162.
        byte[] json = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hello\"}]},"
                + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":100,"
                + "\"candidatesTokenCount\":40,\"cachedContentTokenCount\":25,"
                + "\"thoughtsTokenCount\":15,\"toolUsePromptTokenCount\":7,\"totalTokenCount\":162},"
                + "\"modelVersion\":\"gemini-2.5-pro\"}").getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        // 100 is the provider total; 25 of it was served from cache, so the
        // uncached remainder — what INPUT prices — is 75.
        assertThat(bucket.inputTokens()).isEqualTo(75L);
        // 40 candidates + 15 thinking: Gemini bills thinking at the output rate
        // and reports it separately, so the billed output is 55.
        assertThat(bucket.outputTokens()).isEqualTo(55L);
        assertThat(bucket.cacheReadInputTokens()).isEqualTo(25L);
        assertThat(bucket.reasoningTokens()).isEqualTo(15L);
        assertThat(bucket.totalTokens()).isEqualTo(162L);
        assertThat(bucket.cacheCreationInputTokens()).as("Gemini has no cache-write counter").isZero();
        assertThat(bucket.promptTokens()).isNull();
        assertThat(bucket.completionTokens()).isNull();
        assertThat(bucket.serverToolCalls()).isNull();
        assertThat(bucket.webSearchCalls()).isNull();
        assertThat(bucket.webFetchCalls()).isNull();
    }

    @Test
    @DisplayName("a missing Gemini cachedContentTokenCount stays unobserved, not zero")
    void geminiMissingCachedCountStaysNull() throws Exception {
        byte[] json = "{\"usageMetadata\":{\"promptTokenCount\":12,\"candidatesTokenCount\":3,\"totalTokenCount\":15}}"
                .getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.cacheReadInputTokens()).as("not reported is not the same fact as reported zero").isNull();
    }

    @Test
    @DisplayName("Gemini thoughtsTokenCount is billed as output and marked as reasoning")
    void geminiThinkingIsBilledAsOutput() throws Exception {
        // totalTokenCount = prompt + candidates + toolUse + thoughts, i.e.
        // 10 + 40 + 0 + 15 = 65 — so candidates and thoughts are disjoint, not
        // nested. Gemini charges thinking at the output rate, so the billed output
        // is their sum; reasoningTokens marks the part that was thinking, the same
        // way Anthropic and OpenAI nest reasoning inside their output counters.
        byte[] json = ("{\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":40,"
                + "\"thoughtsTokenCount\":15,\"totalTokenCount\":65}}").getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageJson(new tools.jackson.databind.ObjectMapper(), json);

        assertThat(bucket.outputTokens()).as("40 candidates + 15 thinking").isEqualTo(55L);
        assertThat(bucket.reasoningTokens()).as("the thinking subset of the output above").isEqualTo(15L);
    }

    @Test
    @DisplayName("Gemini streaming usage frames overlay as cumulative totals, never summed")
    void geminiStreamingFramesOverlay() {
        String sse = "data: {\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":10}}\r\n\r\n"
                + "data: {\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":20}}\r\n\r\n"
                + "data: {\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":30}}\r\n\r\n";
        SseUsageObserver observer = new SseUsageObserver();
        var buffer = new DefaultDataBufferFactory().wrap(sse.getBytes(StandardCharsets.UTF_8));
        observer.wrap(Flux.just(buffer)).blockLast();

        assertThat(observer.getObservations()).hasSize(3);
        TokenBucket merged = TokenBucket.EMPTY;
        for (SseUsageObserver.UsageObservation obs : observer.getObservations()) {
            merged = merged
                    .overlay(new TokenBucket(obs.inputTokens(), obs.outputTokens(), obs.cacheCreationInputTokens(),
                            obs.cacheReadInputTokens(), obs.promptTokens(), obs.completionTokens(), obs.totalTokens(),
                            obs.reasoningTokens(), obs.serverToolCalls(), obs.webSearchCalls(), obs.webFetchCalls()));
        }
        assertThat(merged.outputTokens()).as("the last cumulative frame wins").isEqualTo(30L);
        assertThat(merged.outputTokens()).as("cumulative total, not 10 + 20 + 30").isNotEqualTo(60L);
        assertThat(merged.inputTokens()).isEqualTo(10L);
    }

    @Test
    @DisplayName("parses Gemini usageMetadata from a complete non-streaming response tail")
    void parsesGeminiUsageFromACompleteResponseTail() {
        byte[] response = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hi\"}]},"
                + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":100,"
                + "\"candidatesTokenCount\":40,\"cachedContentTokenCount\":25,"
                + "\"thoughtsTokenCount\":15,\"toolUsePromptTokenCount\":7,\"totalTokenCount\":162},"
                + "\"modelVersion\":\"gemini-2.5-pro\"}").getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageTail(new tools.jackson.databind.ObjectMapper(), response);

        // Same fixture as the streaming case: 100 includes the 25 cached tokens,
        // so the uncached input is 75.
        assertThat(bucket.inputTokens()).isEqualTo(75L);
        assertThat(bucket.outputTokens()).as("40 candidates + 15 thinking").isEqualTo(55L);
        assertThat(bucket.cacheReadInputTokens()).isEqualTo(25L);
        assertThat(bucket.reasoningTokens()).isEqualTo(15L);
        assertThat(bucket.totalTokens()).isEqualTo(162L);
    }

    @Test
    @DisplayName("parses Gemini usageMetadata from the truncated tail of a body too large to keep")
    void parsesGeminiUsageFromATruncatedTail() {
        // The window cut the document mid-value; only the tail survives, and the
        // counters object must still be found and parsed.
        byte[] tail = ("\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"...\"}]}}],"
                + "\"usageMetadata\":{\"promptTokenCount\":88,\"candidatesTokenCount\":12,"
                + "\"totalTokenCount\":100}}").getBytes(StandardCharsets.UTF_8);

        TokenBucket bucket = SseUsageObserver.parseUsageTail(new tools.jackson.databind.ObjectMapper(), tail);

        assertThat(bucket.inputTokens()).isEqualTo(88L);
        assertThat(bucket.outputTokens()).isEqualTo(12L);
        assertThat(bucket.totalTokens()).isEqualTo(100L);
    }
}
