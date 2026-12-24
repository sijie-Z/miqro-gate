package com.miqroera.miqrokey.gateway.proxy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Request-side prompt-cache orchestrator (ADR-0023 + ADR-0031 D4, the explicit
 * and bounded exception to the transparent-proxy red line).
 *
 * <p>
 * This is a pure, CPU-only function: no IO, no locks, no blocking. It only runs
 * for keys whose {@code cacheInjectionPolicy} opts into one of the active
 * policies:
 * </p>
 *
 * <ul>
 * <li>{@code OFF} (default): returns the input array reference untouched;</li>
 * <li>{@code BREAKPOINTS} (ADR-0023): Anthropic {@code POST /v1/messages} 5m
 * ephemeral {@code cache_control} markers on array {@code tools}/{@code system}
 * / {@code messages};</li>
 * <li>{@code BREAKPOINTS_1H} (ADR-0031 D4-b): Anthropic
 * {@code POST /v1/messages} 1h extended ephemeral TTL
 * ({@code {"type":"ephemeral","ttl":"1h"}}) plus byte-preserving single-block
 * wrapping of non-empty string {@code system};</li>
 * <li>{@code OPENAI_CACHE_KEY} (ADR-0031 D4-a): OpenAI
 * {@code POST /v1/chat/completions} and {@code POST /v1/responses}
 * deterministic opaque {@code prompt_cache_key} derived from
 * {@code (tenantId, virtualKeyId, sessionId)} when absent;</li>
 * <li>{@code FULL_1H} (ADR-0031 D4): combines {@code BREAKPOINTS_1H} on
 * {@code /v1/messages} and {@code OPENAI_CACHE_KEY} on OpenAI endpoints.</li>
 * </ul>
 *
 * <h2>B1 fixed-point insertion</h2>
 *
 * <p>
 * Every policy preserves the raw bytes verbatim: the injector validates the
 * document with Jackson, locates target spans with an offset scanner, and
 * splices only the added ASCII substrings. Removing the recorded
 * {@link Insertion} spans from the output reproduces the exact input bytes
 * (proven by {@code CacheBreakpointInjectorTest}).
 * </p>
 *
 * <h2>Failure fallback (ADR-0023 §4.5)</h2>
 *
 * <p>
 * Malformed JSON, a non-UTF-8 body, an over-deep document, an unexpected shape
 * or any internal failure returns the original bytes and
 * {@link CacheInjectionOutcome#SKIPPED}. The injector never throws to its
 * caller and never fails the request.
 * </p>
 */
@Component
public final class CacheBreakpointInjector {

    /** Hard cap on existing + injected breakpoints (ADR-0023 §4.1). */
    public static final int MAX_BREAKPOINTS = 4;

    private static final String MESSAGES_PATH = "/v1/messages";
    private static final String CHAT_COMPLETIONS_PATH = "/v1/chat/completions";
    private static final String RESPONSES_PATH = "/v1/responses";

    private static final String POLICY_BREAKPOINTS = "BREAKPOINTS";
    private static final String POLICY_BREAKPOINTS_1H = "BREAKPOINTS_1H";
    private static final String POLICY_OPENAI_CACHE_KEY = "OPENAI_CACHE_KEY";
    private static final String POLICY_FULL_1H = "FULL_1H";

    private static final String PROMPT_CACHE_KEY_DOMAIN = "miqrokey:prompt-cache-key:v1:";

    /**
     * Exact substrings inserted before a target object's closing brace. The
     * no-comma form is used for an empty object so the result stays valid JSON.
     */
    static final byte[] MARKER = ",\"cache_control\":{\"type\":\"ephemeral\"}".getBytes(StandardCharsets.US_ASCII);
    static final byte[] MARKER_WITHOUT_COMMA = "\"cache_control\":{\"type\":\"ephemeral\"}"
            .getBytes(StandardCharsets.US_ASCII);
    static final byte[] MARKER_1H = ",\"cache_control\":{\"type\":\"ephemeral\",\"ttl\":\"1h\"}"
            .getBytes(StandardCharsets.US_ASCII);
    static final byte[] MARKER_1H_WITHOUT_COMMA = "\"cache_control\":{\"type\":\"ephemeral\",\"ttl\":\"1h\"}"
            .getBytes(StandardCharsets.US_ASCII);

    /**
     * Pure-insertion wrapper for non-empty string-valued {@code "system":"..."}
     * under {@code BREAKPOINTS_1H}/{@code FULL_1H}: the original JSON string bytes
     * remain untouched between prefix and suffix.
     */
    private static final byte[] SYSTEM_BLOCK_PREFIX = "[{\"type\":\"text\",\"text\":"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SYSTEM_BLOCK_SUFFIX_1H = ",\"cache_control\":{\"type\":\"ephemeral\",\"ttl\":\"1h\"}}]"
            .getBytes(StandardCharsets.US_ASCII);

    private final ObjectMapper objectMapper;

    public CacheBreakpointInjector(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Legacy 3-arg entry point preserved for callers without session context.
     */
    public Result inject(String path, String cacheInjectionPolicy, byte[] body) {
        return inject(path, cacheInjectionPolicy, body, null, null, null);
    }

    /**
     * Applies the key's opt-in prompt-cache policy to {@code body}.
     *
     * @param path
     *            inbound request path
     * @param cacheInjectionPolicy
     *            the key's policy ({@code OFF}, {@code BREAKPOINTS},
     *            {@code BREAKPOINTS_1H}, {@code OPENAI_CACHE_KEY}, {@code FULL_1H})
     * @param body
     *            buffered request body
     * @param tenantId
     *            authenticated tenant ID (used for opaque OpenAI cache key)
     * @param virtualKeyId
     *            authenticated virtual key ID (used for opaque OpenAI cache key)
     * @param sessionId
     *            optional resolved session ID (used for per-session OpenAI shard
     *            affinity)
     * @return the bytes to forward (same reference when nothing was injected) and
     *         the outcome for metrics
     */
    public Result inject(String path, String cacheInjectionPolicy, byte[] body, UUID tenantId, UUID virtualKeyId,
            String sessionId) {
        try {
            boolean isAnthropicPath = MESSAGES_PATH.equals(path);
            boolean isOpenAiPath = CHAT_COMPLETIONS_PATH.equals(path) || RESPONSES_PATH.equals(path);
            if (!isAnthropicPath && !isOpenAiPath) {
                return Result.notApplicable(body);
            }
            if (!isActivePolicy(cacheInjectionPolicy)) {
                return Result.disabled(body);
            }
            if (isAnthropicPath) {
                if (POLICY_OPENAI_CACHE_KEY.equals(cacheInjectionPolicy)) {
                    return Result.notApplicable(body);
                }
                if (body == null || body.length == 0) {
                    return Result.skipped(body);
                }
                boolean extendedTtl = POLICY_BREAKPOINTS_1H.equals(cacheInjectionPolicy)
                        || POLICY_FULL_1H.equals(cacheInjectionPolicy);
                return doInjectAnthropic(body, extendedTtl);
            }
            // OpenAI paths (/v1/chat/completions, /v1/responses)
            if (!POLICY_OPENAI_CACHE_KEY.equals(cacheInjectionPolicy) && !POLICY_FULL_1H.equals(cacheInjectionPolicy)) {
                return Result.notApplicable(body);
            }
            if (body == null || body.length == 0) {
                return Result.skipped(body);
            }
            return doInjectOpenAiCacheKey(body, tenantId, virtualKeyId, sessionId);
        } catch (Exception | StackOverflowError e) {
            // ADR-0023 §4.5: never fail the request because injection failed.
            // The exception is deliberately swallowed without logging its content:
            // request bodies must never reach logs (E6).
            return Result.skipped(body);
        }
    }

    private static boolean isActivePolicy(String policy) {
        return POLICY_BREAKPOINTS.equals(policy) || POLICY_BREAKPOINTS_1H.equals(policy)
                || POLICY_OPENAI_CACHE_KEY.equals(policy) || POLICY_FULL_1H.equals(policy);
    }

    private Result doInjectAnthropic(byte[] body, boolean extendedTtl) {
        JsonNode root = objectMapper.readTree(body);
        if (root == null || !root.isObject()) {
            return Result.skipped(body);
        }
        int existing = countCacheControls(root);
        int budget = MAX_BREAKPOINTS - existing;
        if (budget <= 0) {
            return Result.skipped(body);
        }
        Span top = ByteScanner.topLevelObject(body);
        byte[] marker = extendedTtl ? MARKER_1H : MARKER;
        byte[] markerNoComma = extendedTtl ? MARKER_1H_WITHOUT_COMMA : MARKER_WITHOUT_COMMA;
        List<Splice> splices = new ArrayList<>(4);
        int logicalBreakpoints = 0;

        // 1. tools: the last element must be an object without a marker.
        if (budget > 0) {
            JsonNode tools = root.get("tools");
            if (tools != null && tools.isArray() && !tools.isEmpty()) {
                JsonNode lastTool = tools.get(tools.size() - 1);
                if (lastTool.isObject() && !lastTool.has("cache_control")) {
                    Span span = ByteScanner.lastElement(body, ByteScanner.member(body, top, "tools"));
                    if (span != null && ByteScanner.isObject(body, span)) {
                        splices.add(ByteScanner.objectTailSplice(body, span, marker, markerNoComma));
                        budget--;
                        logicalBreakpoints++;
                    }
                }
            }
        }

        // 2. system: array of blocks (5m & 1h); non-empty string system is wrapped
        // in-place as a single text block only under BREAKPOINTS_1H / FULL_1H
        // (ADR-0031 D4-b). BREAKPOINTS preserves ADR-0023 §4.2 (skip string).
        if (budget > 0) {
            JsonNode system = root.get("system");
            if (system != null && system.isArray() && !system.isEmpty()) {
                JsonNode lastBlock = system.get(system.size() - 1);
                if (lastBlock.isObject() && !lastBlock.has("cache_control")) {
                    Span span = ByteScanner.lastElement(body, ByteScanner.member(body, top, "system"));
                    if (span != null && ByteScanner.isObject(body, span)) {
                        splices.add(ByteScanner.objectTailSplice(body, span, marker, markerNoComma));
                        budget--;
                        logicalBreakpoints++;
                    }
                }
            } else if (extendedTtl && system != null && system.isTextual() && !system.asText().isEmpty()) {
                Span span = ByteScanner.member(body, top, "system");
                if (span != null && ByteScanner.isString(body, span)) {
                    splices.add(new Splice(span.start(), SYSTEM_BLOCK_PREFIX));
                    splices.add(new Splice(span.end(), SYSTEM_BLOCK_SUFFIX_1H));
                    budget--;
                    logicalBreakpoints++;
                }
            }
        }

        // 3. messages: the last message's content array's last block. A string
        // content is skipped, never converted (ADR-0023 §4.2).
        if (budget > 0) {
            JsonNode messages = root.get("messages");
            if (messages != null && messages.isArray() && !messages.isEmpty()) {
                JsonNode lastMessage = messages.get(messages.size() - 1);
                if (lastMessage.isObject()) {
                    JsonNode content = lastMessage.get("content");
                    if (content != null && content.isArray() && !content.isEmpty()) {
                        JsonNode lastBlock = content.get(content.size() - 1);
                        if (lastBlock.isObject() && !lastBlock.has("cache_control")) {
                            Span messageSpan = ByteScanner.lastElement(body, ByteScanner.member(body, top, "messages"));
                            if (messageSpan != null && ByteScanner.isObject(body, messageSpan)) {
                                Span contentSpan = ByteScanner.member(body, messageSpan, "content");
                                Span blockSpan = ByteScanner.lastElement(body, contentSpan);
                                if (blockSpan != null && ByteScanner.isObject(body, blockSpan)) {
                                    splices.add(ByteScanner.objectTailSplice(body, blockSpan, marker, markerNoComma));
                                    budget--;
                                    logicalBreakpoints++;
                                }
                            }
                        }
                    }
                }
            }
        }

        if (splices.isEmpty()) {
            return Result.skipped(body);
        }
        return Result.injected(ByteScanner.splice(body, splices), logicalBreakpoints, toInsertions(splices));
    }

    private Result doInjectOpenAiCacheKey(byte[] body, UUID tenantId, UUID virtualKeyId, String sessionId) {
        JsonNode root = objectMapper.readTree(body);
        if (root == null || !root.isObject()) {
            return Result.skipped(body);
        }
        // Never overwrite a caller-supplied prompt_cache_key.
        if (root.has("prompt_cache_key")) {
            return Result.skipped(body);
        }
        Span top = ByteScanner.topLevelObject(body);
        String derivedKey = derivePromptCacheKey(tenantId, virtualKeyId, sessionId);
        byte[] withComma = (",\"prompt_cache_key\":\"" + derivedKey + "\"").getBytes(StandardCharsets.US_ASCII);
        byte[] withoutComma = ("\"prompt_cache_key\":\"" + derivedKey + "\"").getBytes(StandardCharsets.US_ASCII);
        List<Splice> splices = List.of(ByteScanner.objectTailSplice(body, top, withComma, withoutComma));
        return Result.injected(ByteScanner.splice(body, splices), 1, toInsertions(splices));
    }

    /**
     * Derives an opaque, deterministic, PII-free OpenAI {@code prompt_cache_key}
     * (36 ASCII chars, well within OpenAI's 64-char limit).
     */
    static String derivePromptCacheKey(UUID tenantId, UUID virtualKeyId, String sessionId) {
        String tenantPart = tenantId != null ? tenantId.toString() : "0";
        String keyPart = virtualKeyId != null ? virtualKeyId.toString() : "0";
        String sessionPart = (sessionId != null && !sessionId.isBlank()) ? sessionId.trim() : "default";
        String material = PROMPT_CACHE_KEY_DOMAIN + tenantPart + ":" + keyPart + ":" + sessionPart;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            return "mqk_" + HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static List<Insertion> toInsertions(List<Splice> splices) {
        List<Insertion> insertions = new ArrayList<>(splices.size());
        for (Splice splice : splices) {
            insertions.add(new Insertion(splice.offset(), splice.bytes().length));
        }
        return insertions;
    }

    /** Total number of {@code cache_control} members anywhere in the document. */
    static int countCacheControls(JsonNode root) {
        int count = 0;
        Deque<JsonNode> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            JsonNode node = stack.pop();
            if (node.isObject() && node.has("cache_control")) {
                count++;
            }
            if (node.isArray() || node.isObject()) {
                for (JsonNode child : node) {
                    stack.push(child);
                }
            }
        }
        return count;
    }

    /**
     * The injector's decision for one request. {@code body} is either the input
     * array itself ({@code DISABLED}, {@code NOT_APPLICABLE}, {@code SKIPPED}) or a
     * new array with the markers spliced in.
     */
    public record Result(byte[] body, CacheInjectionOutcome outcome, int breakpoints, List<Insertion> insertions) {

        public Result {
            insertions = List.copyOf(insertions);
        }

        static Result disabled(byte[] body) {
            return new Result(body, CacheInjectionOutcome.DISABLED, 0, List.of());
        }

        static Result notApplicable(byte[] body) {
            return new Result(body, CacheInjectionOutcome.NOT_APPLICABLE, 0, List.of());
        }

        static Result skipped(byte[] body) {
            return new Result(body, CacheInjectionOutcome.SKIPPED, 0, List.of());
        }

        static Result injected(byte[] body, int breakpoints, List<Insertion> insertions) {
            return new Result(body, CacheInjectionOutcome.INJECTED, breakpoints, insertions);
        }
    }

    /**
     * One spliced substring: {@code length} bytes inserted at {@code offset} in the
     * <b>original</b> body. Exposed so the byte-fidelity test can remove the
     * insertions and prove the remaining bytes are exactly the input.
     */
    public record Insertion(int offset, int length) {
    }

    /** Internal splice operation carrying the exact ASCII bytes to insert. */
    record Splice(int offset, byte[] bytes) {
    }

    /** A byte span {@code [start, end)} of one JSON value. */
    record Span(int start, int end) {
    }

    /**
     * Minimal offset scanner over already-validated JSON. Structural delimiters and
     * escapes are ASCII in UTF-8, so bytes are scanned directly; string contents
     * are never interpreted as structure. Any inconsistency throws and is converted
     * into {@code SKIPPED} by the caller.
     */
    private static final class ByteScanner {

        private ByteScanner() {
        }

        /** Span of the top-level object (including braces). */
        static Span topLevelObject(byte[] b) {
            int start = skipWhitespace(b, 0);
            if (start >= b.length || b[start] != '{') {
                throw new IllegalStateException("not a JSON object");
            }
            return new Span(start, skipValue(b, start));
        }

        /** The value span of a direct member of {@code object}, or null. */
        static Span member(byte[] b, Span object, String name) {
            if (object == null || !isObject(b, object)) {
                return null;
            }
            Span found = null;
            int i = skipWhitespace(b, object.start() + 1);
            while (i < object.end() - 1) {
                byte c = b[i];
                if (c == '}') {
                    break;
                }
                if (c != '"') {
                    throw new IllegalStateException("expected member name");
                }
                int keyEnd = skipString(b, i);
                String key = rawString(b, i, keyEnd);
                i = skipWhitespace(b, keyEnd);
                if (i >= b.length || b[i] != ':') {
                    throw new IllegalStateException("expected ':'");
                }
                i = skipWhitespace(b, i + 1);
                int valueStart = i;
                int valueEnd = skipValue(b, i);
                if (name.equals(key)) {
                    // Last occurrence wins, matching Jackson's ObjectNode.
                    found = new Span(valueStart, valueEnd);
                }
                i = skipWhitespace(b, valueEnd);
                if (i < b.length && b[i] == ',') {
                    i = skipWhitespace(b, i + 1);
                    continue;
                }
                if (i < b.length && b[i] == '}') {
                    break;
                }
                throw new IllegalStateException("unexpected token after member value");
            }
            return found;
        }

        /** Span of the last element of an array span, or null for empty/null. */
        static Span lastElement(byte[] b, Span array) {
            if (array == null || array.start() >= b.length || b[array.start()] != '[') {
                return null;
            }
            Span last = null;
            int i = skipWhitespace(b, array.start() + 1);
            while (i < array.end() - 1) {
                if (b[i] == ']') {
                    break;
                }
                int valueStart = i;
                int valueEnd = skipValue(b, i);
                last = new Span(valueStart, valueEnd);
                i = skipWhitespace(b, valueEnd);
                if (i < b.length && b[i] == ',') {
                    i = skipWhitespace(b, i + 1);
                    continue;
                }
                if (i < b.length && b[i] == ']') {
                    break;
                }
                throw new IllegalStateException("unexpected token after array element");
            }
            return last;
        }

        static boolean isObject(byte[] b, Span span) {
            return span != null && span.start() < b.length && b[span.start()] == '{' && span.end() > span.start()
                    && b[span.end() - 1] == '}';
        }

        static boolean isString(byte[] b, Span span) {
            return span != null && span.start() < b.length && b[span.start()] == '"' && span.end() > span.start() + 1
                    && b[span.end() - 1] == '"';
        }

        /**
         * The insertion immediately before an object's closing brace, picking the
         * comma-free variant when the object is empty ({@code {}}).
         */
        static Splice objectTailSplice(byte[] b, Span object, byte[] withComma, byte[] withoutComma) {
            int offset = object.end() - 1;
            byte[] payload = isEmptyObjectTail(b, offset) ? withoutComma : withComma;
            return new Splice(offset, payload);
        }

        /** Splices the payloads into a new array, leaving the input untouched. */
        static byte[] splice(byte[] b, List<Splice> splices) {
            List<Splice> ordered = new ArrayList<>(splices);
            ordered.sort((left, right) -> Integer.compare(left.offset(), right.offset()));
            int added = 0;
            for (Splice splice : ordered) {
                added += splice.bytes().length;
            }
            byte[] out = new byte[b.length + added];
            int source = 0;
            int target = 0;
            for (Splice splice : ordered) {
                int copy = splice.offset() - source;
                System.arraycopy(b, source, out, target, copy);
                source = splice.offset();
                target += copy;
                byte[] payload = splice.bytes();
                System.arraycopy(payload, 0, out, target, payload.length);
                target += payload.length;
            }
            System.arraycopy(b, source, out, target, b.length - source);
            return out;
        }

        /**
         * True when the object closed by {@code close} has no content: the only
         * non-whitespace byte before the closing brace is the object's own opening
         * brace. Used to choose the comma-free marker for {@code {}} (a leading comma
         * would make the output invalid JSON).
         */
        private static boolean isEmptyObjectTail(byte[] b, int close) {
            for (int i = close - 1; i >= 0; i--) {
                byte c = b[i];
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    continue;
                }
                return c == '{';
            }
            return false;
        }

        private static String rawString(byte[] b, int start, int end) {
            // start points at the opening quote, end just past the closing quote.
            return new String(b, start + 1, end - start - 2, StandardCharsets.ISO_8859_1);
        }

        private static int skipWhitespace(byte[] b, int i) {
            while (i < b.length) {
                byte c = b[i];
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    i++;
                } else {
                    break;
                }
            }
            return i;
        }

        private static int skipString(byte[] b, int i) {
            if (i >= b.length || b[i] != '"') {
                throw new IllegalStateException("expected string");
            }
            i++;
            while (i < b.length) {
                byte c = b[i];
                if (c == '\\') {
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    return i + 1;
                }
                i++;
            }
            throw new IllegalStateException("unterminated string");
        }

        private static int skipValue(byte[] b, int i) {
            int start = skipWhitespace(b, i);
            if (start >= b.length) {
                throw new IllegalStateException("missing value");
            }
            byte first = b[start];
            if (first == '"') {
                return skipString(b, start);
            }
            if (first == '{' || first == '[') {
                int depth = 0;
                int j = start;
                while (j < b.length) {
                    byte c = b[j];
                    if (c == '"') {
                        j = skipString(b, j);
                        continue;
                    }
                    if (c == '{' || c == '[') {
                        depth++;
                    } else if (c == '}' || c == ']') {
                        depth--;
                        if (depth == 0) {
                            return j + 1;
                        }
                    }
                    j++;
                }
                throw new IllegalStateException("unbalanced container");
            }
            // Number, true, false or null: run to the next structural delimiter.
            int j = start;
            while (j < b.length) {
                byte c = b[j];
                if (c == ',' || c == '}' || c == ']' || c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    break;
                }
                j++;
            }
            if (j == start) {
                throw new IllegalStateException("empty value");
            }
            return j;
        }
    }
}
