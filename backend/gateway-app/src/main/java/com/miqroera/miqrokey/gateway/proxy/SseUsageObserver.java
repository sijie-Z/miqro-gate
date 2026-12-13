package com.miqroera.miqrokey.gateway.proxy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.domain.usage.TokenBucket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import reactor.core.publisher.Flux;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Observes bounded usage metadata from an SSE response without changing the
 * response buffers or retaining event bodies.
 *
 * <p>
 * Supports Anthropic Messages, OpenAI Responses, OpenAI Chat Completions, and
 * Google Gemini {@code generateContent} SSE usage formats. The observer
 * searches for a {@code "usage"} JSON object at common nesting levels — or
 * Gemini's root-level {@code "usageMetadata"} — and extracts numeric token
 * fields. The same extraction ({@link #parseUsageJson}) serves non-streaming
 * JSON responses, where usage lives in the body instead of SSE events.
 * </p>
 */
public final class SseUsageObserver {

    static final int DEFAULT_MAX_EVENT_BYTES = 256 * 1024;

    /** Maximum number of usage observations retained per request. */
    static final int DEFAULT_MAX_OBSERVATIONS = 10;

    private static final Logger log = LoggerFactory.getLogger(SseUsageObserver.class);

    private final ObjectMapper objectMapper;
    private final int maxEventBytes;
    private final int maxObservations;
    private final ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream();
    private final ByteArrayOutputStream eventData = new ByteArrayOutputStream();
    private final List<TokenBucket> observations = new ArrayList<>();
    private boolean discardingLine;
    private boolean discardingEvent;
    private boolean observationLimitReached;
    private boolean flushed;

    public SseUsageObserver() {
        this(new ObjectMapper(), DEFAULT_MAX_EVENT_BYTES);
    }

    SseUsageObserver(ObjectMapper objectMapper, int maxEventBytes) {
        this(objectMapper, maxEventBytes, DEFAULT_MAX_OBSERVATIONS);
    }

    SseUsageObserver(ObjectMapper objectMapper, int maxEventBytes, int maxObservations) {
        this.objectMapper = objectMapper;
        this.maxEventBytes = maxEventBytes;
        this.maxObservations = maxObservations;
    }

    /**
     * Passes every buffer through unchanged while observing a bounded copy.
     *
     * <p>
     * The terminal stages flush the pending event: a response that ends right after
     * its last {@code data:} line, with no trailing blank line, leaves that event
     * undelivered, and its usage would never be observed. A provider that drops the
     * connection mid-stream gets the same treatment so whatever was already in hand
     * is still counted. Flushing is pure observation — it never touches the
     * response bytes, which have already gone through {@code doOnNext} untouched.
     * </p>
     */
    public Flux<DataBuffer> wrap(Flux<DataBuffer> body) {
        return body.doOnNext(this::observe).doOnComplete(this::flushPendingEvent).doOnCancel(this::flushPendingEvent)
                .doOnError(e -> flushPendingEvent());
    }

    /**
     * Dispatches whatever the buffers left un-dispatched, exactly once. A
     * half-written line is completed as if the stream had ended it, so a truncated
     * final frame still yields its usage when the fragment happens to be
     * well-formed JSON.
     */
    private void flushPendingEvent() {
        if (flushed) {
            return;
        }
        flushed = true;
        if (discardingLine) {
            discardingLine = false;
            lineBuffer.reset();
            return;
        }
        if (lineBuffer.size() > 0) {
            completeLine();
        }
        dispatchEvent();
    }

    private void observe(DataBuffer buffer) {
        int originalReadPosition = buffer.readPosition();
        byte[] bytes = new byte[buffer.readableByteCount()];
        buffer.read(bytes);
        buffer.readPosition(originalReadPosition);

        for (byte value : bytes) {
            if (value == '\n') {
                completeLine();
            } else if (!discardingLine) {
                if (lineBuffer.size() >= maxEventBytes) {
                    lineBuffer.reset();
                    discardingLine = true;
                } else {
                    lineBuffer.write(value);
                }
            }
        }
    }

    private void completeLine() {
        if (discardingLine) {
            discardingLine = false;
            discardingEvent = true;
            log.debug("SSE usage observer discarded an oversized event");
            return;
        }

        byte[] line = lineBuffer.toByteArray();
        lineBuffer.reset();
        int length = line.length;
        if (length > 0 && line[length - 1] == '\r') {
            length--;
        }

        if (length == 0) {
            dispatchEvent();
            return;
        }
        if (discardingEvent || length < 5 || line[0] != 'd' || line[1] != 'a' || line[2] != 't' || line[3] != 'a'
                || line[4] != ':') {
            return;
        }

        int valueStart = length > 5 && line[5] == ' ' ? 6 : 5;
        int valueLength = length - valueStart;
        int separatorLength = eventData.size() == 0 ? 0 : 1;
        if (eventData.size() + separatorLength + valueLength > maxEventBytes) {
            eventData.reset();
            discardingEvent = true;
            log.debug("SSE usage observer discarded an oversized event");
            return;
        }
        if (separatorLength == 1) {
            eventData.write('\n');
        }
        eventData.write(line, valueStart, valueLength);
    }

    private void dispatchEvent() {
        if (!discardingEvent && eventData.size() > 0) {
            extractUsage(eventData.toByteArray());
        }
        eventData.reset();
        discardingEvent = false;
    }

    /**
     * Extracts usage metadata from a completed SSE event JSON object.
     *
     * <p>
     * Tries the following nesting patterns in order:
     * <ol>
     * <li>Root-level {@code "usage"} (common to all protocols)</li>
     * <li>{@code "message"."usage"} (Anthropic {@code message_start} events)</li>
     * <li>{@code "response"."usage"} (OpenAI Responses {@code response.completed}
     * events)</li>
     * </ol>
     * </p>
     *
     * <p>
     * Reasoning tokens are extracted from {@code output_tokens_details} (OpenAI
     * Responses) or {@code completion_tokens_details} (OpenAI Chat), or from
     * Gemini's {@code usageMetadata.thoughtsTokenCount}.
     * </p>
     */
    private void extractUsage(byte[] jsonBytes) {
        TokenBucket bucket = parseUsageJson(objectMapper, jsonBytes);
        if (bucket.isEmpty()) {
            return;
        }
        observations.add(bucket);
        // Bounded memory without losing the tail: provider counters are cumulative
        // within a response, so the LAST frames are the authoritative totals. The
        // old behaviour stopped observing at the cap, which pinned the recorded
        // value to frame #N while the response kept going — a long stream recorded
        // only its first tenth. Fold the two oldest frames instead (overlay is
        // "later non-null field wins", so folding them is lossless) and keep
        // appending; every frame after the fold is still observed.
        while (observations.size() > maxObservations) {
            TokenBucket folded = observations.get(0).overlay(observations.get(1));
            observations.remove(0);
            observations.set(0, folded);
            if (!observationLimitReached) {
                observationLimitReached = true;
                log.debug("SSE usage observer reached the observation limit ({}); folding older frames",
                        maxObservations);
            }
        }
        log.debug("SSE usage metadata observed");
    }

    /**
     * Extracts usage metadata from a JSON body (an SSE event or a non-streaming
     * response).
     *
     * <p>
     * Tries the following nesting patterns in order:
     * <ol>
     * <li>Root-level {@code "usage"} (common to all protocols)</li>
     * <li>{@code "message"."usage"} (Anthropic {@code message_start} events and
     * Messages responses)</li>
     * <li>{@code "response"."usage"} (OpenAI Responses {@code response.completed}
     * events and Responses responses)</li>
     * <li>Root-level {@code "usageMetadata"} (Google Gemini
     * {@code generateContent}; checked last so the three shapes above parse exactly
     * as they did before ADR-0030 D6)</li>
     * </ol>
     * </p>
     *
     * <p>
     * Reasoning tokens are extracted from {@code output_tokens_details} (OpenAI
     * Responses) or {@code completion_tokens_details} (OpenAI Chat). Cache counters
     * fall back through the OpenAI standard nested paths
     * ({@code input_tokens_details.cached_tokens} /
     * {@code prompt_tokens_details.cached_tokens} / the write counterparts) and
     * DeepSeek's flat {@code prompt_cache_hit_tokens} when the Anthropic-standard
     * names are absent (#767). OpenAI-family counters include the cached tokens in
     * the primary prompt count, so the parse normalises input to exclude them —
     * every token is billed by exactly one rate bucket. Returns
     * {@link TokenBucket#EMPTY} when no usage object is present or the body is not
     * parseable.
     * </p>
     */
    /**
     * Extracts usage from a response body that was too large to keep whole, using
     * only its retained tail.
     *
     * <p>
     * The tail of an oversized body is not a parsable JSON document: it starts
     * mid-value and may end mid-value too. Rather than guessing at the document
     * shape, this scans for the last {@code "usage"} — or Gemini's
     * {@code "usageMetadata"} — key and parses the balanced object that follows it.
     * Every protocol puts the counters at the tail of the response, so that object
     * is inside the window whenever the window is large enough to contain it — and
     * if it is not, this returns {@link TokenBucket#EMPTY}, which the caller
     * already records as "usage missing" rather than inventing a number.
     * </p>
     *
     * <p>
     * The balanced-object scan is bracket counting over the raw bytes, ignoring
     * braces inside JSON strings and their escapes. It never interprets content —
     * it only locates the object boundaries and hands the slice to the ordinary
     * parser, so all the protocol-specific normalisation stays in one place.
     * </p>
     */
    public static TokenBucket parseUsageTail(ObjectMapper objectMapper, byte[] tailBytes) {
        if (tailBytes == null || tailBytes.length == 0) {
            return TokenBucket.EMPTY;
        }
        // Gemini names the counters object "usageMetadata"; every other protocol
        // names it "usage". The later occurrence in the tail wins — that is the
        // one at the end of the document, which is where providers put their
        // counters. Existing bodies contain at most one of the two keys, so the
        // selection is unchanged for them.
        int keyAt = lastIndexOf(tailBytes, "\"usage\"");
        String usageKey = "usage";
        int geminiKeyAt = lastIndexOf(tailBytes, "\"usageMetadata\"");
        if (geminiKeyAt > keyAt) {
            keyAt = geminiKeyAt;
            usageKey = "usageMetadata";
        }
        if (keyAt < 0) {
            return TokenBucket.EMPTY;
        }
        int colonAt = keyAt + usageKey.length() + 2;
        while (colonAt < tailBytes.length && isJsonWhitespace(tailBytes[colonAt])) {
            colonAt++;
        }
        if (colonAt >= tailBytes.length || tailBytes[colonAt] != ':') {
            return TokenBucket.EMPTY;
        }
        int startAt = colonAt + 1;
        while (startAt < tailBytes.length && isJsonWhitespace(tailBytes[startAt])) {
            startAt++;
        }
        if (startAt >= tailBytes.length || tailBytes[startAt] != '{') {
            return TokenBucket.EMPTY;
        }
        int endAt = endOfBalancedObject(tailBytes, startAt);
        if (endAt < 0) {
            // The window cut the object short. A truncated usage object cannot be
            // trusted field by field: a missing output_tokens would read as "the
            // provider never billed output", which is a wrong number, not a gap.
            return TokenBucket.EMPTY;
        }
        byte[] usageObject = java.util.Arrays.copyOfRange(tailBytes, startAt, endAt + 1);
        // parseUsageJson looks for the counters under the detected key (root,
        // message, or response). The slice is the counters themselves, so wrap it
        // in that key rather than duplicating the field extraction here:
        // slice {"input_tokens":120,...}
        // wrapped {"usage":{"input_tokens":120,...}}
        byte[] prefix = ("{\"" + usageKey + "\":").getBytes(StandardCharsets.US_ASCII);
        byte[] wrapped = new byte[prefix.length + usageObject.length + 1];
        System.arraycopy(prefix, 0, wrapped, 0, prefix.length);
        System.arraycopy(usageObject, 0, wrapped, prefix.length, usageObject.length);
        wrapped[wrapped.length - 1] = '}';
        return parseUsageJson(objectMapper, wrapped);
    }

    private static int endOfBalancedObject(byte[] bytes, int openAt) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = openAt; i < bytes.length; i++) {
            byte b = bytes[i];
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (b == '\\') {
                    escaped = true;
                } else if (b == '"') {
                    inString = false;
                }
                continue;
            }
            if (b == '"') {
                inString = true;
            } else if (b == '{') {
                depth++;
            } else if (b == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int lastIndexOf(byte[] haystack, String needle) {
        byte[] target = needle.getBytes(StandardCharsets.US_ASCII);
        outer: for (int i = haystack.length - target.length; i >= 0; i--) {
            for (int j = 0; j < target.length; j++) {
                if (haystack[i + j] != target[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static boolean isJsonWhitespace(byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\r';
    }

    public static TokenBucket parseUsageJson(ObjectMapper objectMapper, byte[] jsonBytes) {
        try {
            JsonNode root = objectMapper.readTree(jsonBytes);

            JsonNode usage = root.get("usage");
            if (usage == null && root.has("message")) {
                usage = root.path("message").get("usage");
            }
            if (usage == null && root.has("response")) {
                usage = root.path("response").get("usage");
            }
            if (usage == null || !usage.isObject()) {
                // Gemini reports the counters under root-level "usageMetadata", a
                // key none of the other protocols use. This branch is checked
                // LAST on purpose: every body that carries one of the three
                // established shapes takes the identical path it took before
                // ADR-0030 D6, byte for byte.
                JsonNode usageMetadata = root.get("usageMetadata");
                return usageMetadata != null && usageMetadata.isObject()
                        ? geminiUsage(usageMetadata)
                        : TokenBucket.EMPTY;
            }

            Long reasoningTokens = null;
            if (usage.has("output_tokens_details")) {
                reasoningTokens = longValue(usage.path("output_tokens_details"), "reasoning_tokens");
            }
            if (reasoningTokens == null && usage.has("completion_tokens_details")) {
                reasoningTokens = longValue(usage.path("completion_tokens_details"), "reasoning_tokens");
            }

            // Cache reads, in precedence order (#767): the Anthropic-standard
            // name, the OpenAI *standard nested* paths (Responses'
            // input_tokens_details / Chat's prompt_tokens_details — cc-switch's
            // fallback chain), then DeepSeek's flat prompt_cache_hit_tokens.
            Long cacheRead = longValue(usage, "cache_read_input_tokens");
            boolean openAiInclusiveCounters = false;
            if (cacheRead == null) {
                cacheRead = nestedLong(usage, "input_tokens_details", "cached_tokens");
                if (cacheRead == null) {
                    cacheRead = nestedLong(usage, "prompt_tokens_details", "cached_tokens");
                }
                if (cacheRead == null) {
                    cacheRead = longValue(usage, "prompt_cache_hit_tokens");
                }
                openAiInclusiveCounters = cacheRead != null;
            }
            // Cache writes: Anthropic name, then the OpenAI nested write counters.
            // prompt_cache_miss_tokens is NOT a write: DeepSeek bills misses at
            // the plain input rate, so it must stay inside the input count
            // (mapping it to cache-creation priced it at the wrong rate — #767).
            Long cacheCreation = longValue(usage, "cache_creation_input_tokens");
            if (cacheCreation == null) {
                cacheCreation = nestedLong(usage, "input_tokens_details", "cache_write_tokens");
            }
            if (cacheCreation == null) {
                cacheCreation = nestedLong(usage, "prompt_tokens_details", "cache_write_tokens");
            }

            Long inputTokens = longValue(usage, "input_tokens");
            Long promptTokens = longValue(usage, "prompt_tokens");
            if (openAiInclusiveCounters) {
                // OpenAI-family counters INCLUDE the cached tokens in the primary
                // prompt count, while the Anthropic-standard form excludes them.
                // Normalise to "input excludes cache" so every token is billed by
                // exactly one rate bucket (input × inputPrice + read × readPrice)
                // instead of counting the cached part twice (#767).
                if (inputTokens != null) {
                    inputTokens = Math.max(0, inputTokens - cacheRead);
                } else if (promptTokens != null) {
                    promptTokens = Math.max(0, promptTokens - cacheRead);
                }
            }

            ServerToolUse serverToolUse = serverToolUse(usage);
            return new TokenBucket(inputTokens, longValue(usage, "output_tokens"), cacheCreation, cacheRead,
                    promptTokens, longValue(usage, "completion_tokens"), longValue(usage, "total_tokens"),
                    reasoningTokens, serverToolUse.totalCalls(), serverToolUse.webSearchCalls(),
                    serverToolUse.webFetchCalls());
        } catch (Exception ignored) {
            // Observation must never affect or expose the proxied response.
            log.debug("Usage metadata could not be parsed");
            return TokenBucket.EMPTY;
        }
    }

    /**
     * Maps Google Gemini {@code usageMetadata} onto the shared bucket (ADR-0030
     * D6).
     *
     * <p>
     * {@code thoughtsTokenCount} is folded into output <b>and</b> kept as the
     * reasoning marker: Gemini's {@code candidatesTokenCount} excludes thoughts
     * while Google bills them at the output rate, so charging candidates alone
     * would under-bill. {@code reasoningTokens} is observation only — the shared
     * pricing model has no separate reasoning dimension. {@code
     * toolUsePromptTokenCount} has no corresponding dimension and is deliberately
     * not mapped (ADR-0030 Q3); {@code totalTokenCount} is kept verbatim as the
     * completeness witness.
     * </p>
     *
     * <p>
     * Gemini has no cache-write counter: cached content is only ever read back,
     * never billed as a creation, so {@code cacheCreationInputTokens} is 0 — a fact
     * about this protocol, not an invented stand-in. Everything else that the
     * response does not report stays {@code null} ("not observed", never zero).
     * </p>
     */
    private static TokenBucket geminiUsage(JsonNode usageMetadata) {
        // Gemini's promptTokenCount ALREADY includes the cached portion;
        // cachedContentTokenCount is a subset of it, not an additive field. Our
        // inputTokens means the uncached remainder (Anthropic reports the two
        // additively), so subtracting here keeps every downstream consumer —
        // pricing above all — from charging the same tokens twice.
        Long prompt = longValue(usageMetadata, "promptTokenCount");
        Long cached = longValue(usageMetadata, "cachedContentTokenCount");
        Long uncachedInput = prompt == null ? null : (cached == null ? prompt : Math.max(0L, prompt - cached));
        // Gemini bills thinking at the output rate but reports it OUTSIDE
        // candidatesTokenCount: totalTokenCount = prompt + candidates + toolUsePrompt
        // + thoughts, so the two are disjoint, not nested. Our outputTokens is the
        // billed output and reasoningTokens is a marker inside it (Anthropic and
        // OpenAI both nest reasoning inside their output counters), so folding
        // thoughts into output here is what keeps Gemini from under-charging.
        Long candidates = longValue(usageMetadata, "candidatesTokenCount");
        Long thoughts = longValue(usageMetadata, "thoughtsTokenCount");
        Long billedOutput = candidates == null ? null : (thoughts == null ? candidates : candidates + thoughts);
        return new TokenBucket(uncachedInput, billedOutput, 0L, longValue(usageMetadata, "cachedContentTokenCount"),
                null, null, longValue(usageMetadata, "totalTokenCount"), longValue(usageMetadata, "thoughtsTokenCount"),
                null, null, null);
    }

    private static Long longValue(JsonNode usage, String fieldName) {
        JsonNode value = usage.get(fieldName);
        return value != null && value.canConvertToLong() ? value.longValue() : null;
    }

    /**
     * Provider-side tool counters reported under {@code usage.server_tool_use}.
     *
     * <p>
     * Anthropic reports server tools there as named counters (today
     * {@code web_search_requests} and {@code web_fetch_requests}). Each named
     * counter is kept <b>individually</b>, and the numeric counters are also summed
     * into one "total calls" fact (ADR-0028 D4: the total is the completeness
     * witness for tool kinds we do not recognise). Non-numeric entries are ignored
     * by the sum; a named counter that is missing or non-numeric stays
     * {@code null}, which is "not reported", not zero.
     * </p>
     *
     * <p>
     * A missing {@code server_tool_use} object — or one with no numeric counters —
     * yields three nulls: the provider did not report a count, which is not the
     * same fact as reporting zero. An object that contains only
     * {@code web_search_requests} deliberately leaves {@code webFetchCalls} null.
     * </p>
     */
    private static ServerToolUse serverToolUse(JsonNode usage) {
        JsonNode serverToolUse = usage.get("server_tool_use");
        if (serverToolUse == null || !serverToolUse.isObject()) {
            return ServerToolUse.NONE;
        }
        long total = 0;
        boolean reported = false;
        for (var entry : serverToolUse.properties()) {
            JsonNode value = entry.getValue();
            if (value.isNumber()) {
                total += value.longValue();
                reported = true;
            }
        }
        return new ServerToolUse(reported ? total : null, longValue(serverToolUse, "web_search_requests"),
                longValue(serverToolUse, "web_fetch_requests"));
    }

    /** The three server-tool facts read from one usage object (all nullable). */
    private record ServerToolUse(Long totalCalls, Long webSearchCalls, Long webFetchCalls) {

        private static final ServerToolUse NONE = new ServerToolUse(null, null, null);
    }

    /** A numeric field inside a nested usage object ({@code *_tokens_details}). */
    private static Long nestedLong(JsonNode usage, String container, String field) {
        JsonNode inner = usage.get(container);
        return inner != null && inner.isObject() ? longValue(inner, field) : null;
    }

    /**
     * Returns token counters only. Event JSON and model content are never retained.
     */
    public List<UsageObservation> getObservations() {
        return observations.stream()
                .map(b -> new UsageObservation(b.inputTokens(), b.outputTokens(), b.cacheCreationInputTokens(),
                        b.cacheReadInputTokens(), b.promptTokens(), b.completionTokens(), b.totalTokens(),
                        b.reasoningTokens(), b.serverToolCalls(), b.webSearchCalls(), b.webFetchCalls()))
                .toList();
    }

    /**
     * Observed usage metadata from a single SSE event.
     *
     * <p>
     * Fields that are not present in the event are {@code null}. Different
     * protocols populate different subsets of fields:
     * <ul>
     * <li>Anthropic: {@code input_tokens}, {@code output_tokens},
     * {@code cache_creation_input_tokens}, {@code cache_read_input_tokens}</li>
     * <li>OpenAI Responses: {@code input_tokens}, {@code output_tokens},
     * {@code reasoning_tokens} (via {@code output_tokens_details})</li>
     * <li>OpenAI Chat: {@code prompt_tokens}, {@code completion_tokens},
     * {@code total_tokens}, {@code reasoning_tokens} (via
     * {@code completion_tokens_details})</li>
     * <li>Anthropic server tools: {@code serverToolCalls}, the sum of the numeric
     * counters under {@code usage.server_tool_use}; {@code webSearchCalls} /
     * {@code webFetchCalls}, the same object's named counters kept individually
     * (each {@code null} when the provider did not report that counter)</li>
     * </ul>
     * </p>
     */
    public record UsageObservation(Long inputTokens, Long outputTokens, Long cacheCreationInputTokens,
            Long cacheReadInputTokens, Long promptTokens, Long completionTokens, Long totalTokens, Long reasoningTokens,
            Long serverToolCalls, Long webSearchCalls, Long webFetchCalls) {

        /**
         * Observation without the per-kind server-tool counters ({@code null} =
         * unknown).
         */
        public UsageObservation(Long inputTokens, Long outputTokens, Long cacheCreationInputTokens,
                Long cacheReadInputTokens, Long promptTokens, Long completionTokens, Long totalTokens,
                Long reasoningTokens, Long serverToolCalls) {
            this(inputTokens, outputTokens, cacheCreationInputTokens, cacheReadInputTokens, promptTokens,
                    completionTokens, totalTokens, reasoningTokens, serverToolCalls, null, null);
        }

        /** Observation without provider-side tool counters ({@code null} = unknown). */
        public UsageObservation(Long inputTokens, Long outputTokens, Long cacheCreationInputTokens,
                Long cacheReadInputTokens, Long promptTokens, Long completionTokens, Long totalTokens,
                Long reasoningTokens) {
            this(inputTokens, outputTokens, cacheCreationInputTokens, cacheReadInputTokens, promptTokens,
                    completionTokens, totalTokens, reasoningTokens, null, null, null);
        }
    }
}
