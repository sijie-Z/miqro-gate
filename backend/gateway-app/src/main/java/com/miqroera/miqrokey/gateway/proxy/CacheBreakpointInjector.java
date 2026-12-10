package com.miqroera.miqrokey.gateway.proxy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Request-side prompt-cache breakpoint injector (ADR-0023, the explicit and
 * bounded exception to the transparent-proxy red line).
 *
 * <p>
 * This is a pure, CPU-only function: no IO, no locks, no blocking. It only runs
 * for a key whose {@code cacheInjectionPolicy} is {@code BREAKPOINTS} and only
 * for {@code POST /v1/messages}; every other request is returned as the same
 * byte array reference, untouched.
 * </p>
 *
 * <h2>B1 fixed-point insertion</h2>
 *
 * <p>
 * The raw bytes are preserved. The injector validates the document with
 * Jackson, then locates the exact closing brace of the target object with an
 * offset scanner and splices in {@code ,"cache_control":{"type":"ephemeral"}}
 * at that offset. It never parses-and-reserializes: apart from the inserted
 * substrings the output is byte-identical to the input (proven by
 * {@code CacheBreakpointInjectorTest}).
 * </p>
 *
 * <h2>Injection order and budget (ADR-0023 §4.1)</h2>
 *
 * <ul>
 * <li>{@code tools} last element → {@code system} last block → last message's
 * last content block;</li>
 * <li>budget = 4 − existing {@code cache_control} count; budget ≤ 0 injects
 * nothing;</li>
 * <li>existing markers are never removed or reordered; a target that already
 * carries one is skipped and the next position is tried.</li>
 * </ul>
 *
 * <h2>Structural boundaries (ADR-0023 §4.2)</h2>
 *
 * <p>
 * A string-valued {@code system} or {@code messages[].content} is never
 * converted into a block array — the position is skipped. Empty {@code tools}
 * or {@code messages} arrays, non-object elements and any structure the scanner
 * cannot prove are skipped.
 * </p>
 *
 * <h2>Failure fallback (ADR-0023 §4.5)</h2>
 *
 * <p>
 * Malformed JSON, a non-UTF-8 body, an over-deep document, an unexpected shape
 * or any internal failure returns the original bytes and
 * {@link CacheInjectionOutcome#SKIPPED}. The injector never throws to its
 * caller and never fails the request: the worst outcome is "no cache
 * breakpoints were added".
 * </p>
 */
@Component
public final class CacheBreakpointInjector {

    /** Hard cap on existing + injected breakpoints (ADR-0023 §4.1). */
    public static final int MAX_BREAKPOINTS = 4;

    private static final String MESSAGES_PATH = "/v1/messages";
    private static final String POLICY_BREAKPOINTS = "BREAKPOINTS";

    /**
     * The exact substring inserted before the target object's closing brace. The
     * no-comma form is used for an empty object so the result stays valid JSON.
     */
    static final byte[] MARKER = ",\"cache_control\":{\"type\":\"ephemeral\"}".getBytes(StandardCharsets.US_ASCII);
    static final byte[] MARKER_WITHOUT_COMMA = "\"cache_control\":{\"type\":\"ephemeral\"}"
            .getBytes(StandardCharsets.US_ASCII);

    private final ObjectMapper objectMapper;

    public CacheBreakpointInjector(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * @param path
     *            the inbound request path; only {@code /v1/messages} is eligible
     * @param cacheInjectionPolicy
     *            the key's policy ({@code OFF}/{@code BREAKPOINTS}); anything but
     *            {@code BREAKPOINTS} disables injection
     * @param body
     *            the buffered request body
     * @return the bytes to forward (the same reference when nothing was injected)
     *         and the outcome for metrics
     */
    public Result inject(String path, String cacheInjectionPolicy, byte[] body) {
        try {
            if (!MESSAGES_PATH.equals(path)) {
                return Result.notApplicable(body);
            }
            if (!POLICY_BREAKPOINTS.equals(cacheInjectionPolicy)) {
                return Result.disabled(body);
            }
            if (body == null || body.length == 0) {
                return Result.skipped(body);
            }
            return doInject(body);
        } catch (Exception | StackOverflowError e) {
            // ADR-0023 §4.5: never fail the request because injection failed.
            // The exception is deliberately swallowed without logging its content:
            // request bodies must never reach logs (E6).
            return Result.skipped(body);
        }
    }

    private Result doInject(byte[] body) {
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
        List<Insertion> insertions = new ArrayList<>(3);

        // 1. tools: the last element must be an object without a marker.
        if (budget > 0) {
            JsonNode tools = root.get("tools");
            if (tools != null && tools.isArray() && !tools.isEmpty()) {
                JsonNode lastTool = tools.get(tools.size() - 1);
                if (lastTool.isObject() && !lastTool.has("cache_control")) {
                    Span span = ByteScanner.lastElement(body, ByteScanner.member(body, top, "tools"));
                    if (span != null && ByteScanner.isObject(body, span)) {
                        insertions.add(ByteScanner.insertion(body, span));
                        budget--;
                    }
                }
            }
        }

        // 2. system: array of blocks only. A string system is skipped, never
        // converted (ADR-0023 §4.2).
        if (budget > 0) {
            JsonNode system = root.get("system");
            if (system != null && system.isArray() && !system.isEmpty()) {
                JsonNode lastBlock = system.get(system.size() - 1);
                if (lastBlock.isObject() && !lastBlock.has("cache_control")) {
                    Span span = ByteScanner.lastElement(body, ByteScanner.member(body, top, "system"));
                    if (span != null && ByteScanner.isObject(body, span)) {
                        insertions.add(ByteScanner.insertion(body, span));
                        budget--;
                    }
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
                                    insertions.add(ByteScanner.insertion(body, blockSpan));
                                    budget--;
                                }
                            }
                        }
                    }
                }
            }
        }

        if (insertions.isEmpty()) {
            return Result.skipped(body);
        }
        return Result.injected(ByteScanner.splice(body, insertions), insertions);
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

        static Result injected(byte[] body, List<Insertion> insertions) {
            return new Result(body, CacheInjectionOutcome.INJECTED, insertions.size(), insertions);
        }
    }

    /**
     * One spliced substring: {@code length} bytes inserted at {@code offset} in the
     * <b>original</b> body. Exposed so the byte-fidelity test can remove the
     * insertions and prove the remaining bytes are exactly the input.
     */
    public record Insertion(int offset, int length) {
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

        /** The insertion point immediately before an object's closing brace. */
        static Insertion insertion(byte[] b, Span object) {
            int offset = object.end() - 1;
            int length = (isEmptyObjectTail(b, offset) ? MARKER_WITHOUT_COMMA : MARKER).length;
            return new Insertion(offset, length);
        }

        /** Splices the markers into a new array, leaving the input untouched. */
        static byte[] splice(byte[] b, List<Insertion> insertions) {
            List<Insertion> ordered = new ArrayList<>(insertions);
            ordered.sort((left, right) -> Integer.compare(left.offset(), right.offset()));
            int added = 0;
            for (Insertion insertion : ordered) {
                added += insertion.length();
            }
            byte[] out = new byte[b.length + added];
            int source = 0;
            int target = 0;
            for (Insertion insertion : ordered) {
                int copy = insertion.offset() - source;
                System.arraycopy(b, source, out, target, copy);
                source = insertion.offset();
                target += copy;
                byte[] marker = isEmptyObjectTail(b, insertion.offset()) ? MARKER_WITHOUT_COMMA : MARKER;
                System.arraycopy(marker, 0, out, target, marker.length);
                target += marker.length;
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
