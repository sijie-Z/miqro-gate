package com.miqroera.miqrokey.gateway.proxy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the ADR-0023 B1 injector. The central proof is byte fidelity:
 * removing the recorded insertions from the returned body must reproduce the
 * original bytes exactly, while the parsed result carries the added
 * {@code cache_control} fields.
 */
@DisplayName("CacheBreakpointInjector (ADR-0023 B1)")
class CacheBreakpointInjectorTest {

    private static final String PATH = "/v1/messages";
    private static final String ON = "BREAKPOINTS";
    private static final String OFF = "OFF";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CacheBreakpointInjector injector = new CacheBreakpointInjector(objectMapper);

    @Test
    @DisplayName("OFF forwards the same byte array and reports DISABLED")
    void offIsByteIdenticalAndDisabled() {
        byte[] body = bytes("{\"tools\":[{\"name\":\"t\"}],\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        CacheBreakpointInjector.Result result = injector.inject(PATH, OFF, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.DISABLED);
        assertThat(result.body()).isSameAs(body);
        assertThat(result.insertions()).isEmpty();
    }

    @Test
    @DisplayName("only POST /v1/messages is eligible")
    void otherPathsAreNotApplicable() {
        byte[] body = bytes("{\"model\":\"m\"}");

        for (String path : List.of("/v1/chat/completions", "/v1/responses",
                "/v1beta/models/gemini-2.5-pro:generateContent")) {
            CacheBreakpointInjector.Result result = injector.inject(path, ON, body);
            assertThat(result.outcome()).as(path).isEqualTo(CacheInjectionOutcome.NOT_APPLICABLE);
            assertThat(result.body()).as(path).isSameAs(body);
        }
    }

    @Test
    @DisplayName("injects one breakpoint at the last tool when there are no existing markers")
    void injectsAtLastTool() {
        String json = "{\"model\":\"m\",\"tools\":[{\"name\":\"a\",\"input_schema\":{}},"
                + "{\"name\":\"b\",\"input_schema\":{\"type\":\"object\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(result.breakpoints()).isEqualTo(1);
        JsonNode root = objectMapper.readTree(result.body());
        assertThat(root.get("tools").get(1).has("cache_control")).isTrue();
        assertThat(root.get("tools").get(0).has("cache_control")).isFalse();
        // messages[] carries a string content: never converted, never injected.
        assertThat(root.get("messages").get(0).get("content").isTextual()).isTrue();
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("injects tools → system → messages in order, up to the budget of 4")
    void injectsAllThreePositionsInOrder() {
        String json = "{\"model\":\"m\",\"system\":[{\"type\":\"text\",\"text\":\"s1\"},"
                + "{\"type\":\"text\",\"text\":\"s2\"}],\"tools\":[{\"name\":\"t\"}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"a\"},"
                + "{\"type\":\"text\",\"text\":\"b\"}]}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(result.breakpoints()).isEqualTo(3);
        JsonNode root = objectMapper.readTree(result.body());
        assertThat(root.get("tools").get(0).has("cache_control")).isTrue();
        assertThat(root.get("system").get(1).has("cache_control")).isTrue();
        assertThat(root.get("messages").get(0).get("content").get(1).has("cache_control")).isTrue();
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("top-up honours existing breakpoints: 2 existing → exactly 2 more")
    void budgetIsFourMinusExisting() {
        String json = "{\"system\":[{\"type\":\"text\",\"text\":\"s1\",\"cache_control\":{\"type\":\"ephemeral\"}},"
                + "{\"type\":\"text\",\"text\":\"s2\"}],"
                + "\"tools\":[{\"name\":\"t1\",\"cache_control\":{\"type\":\"ephemeral\"}},{\"name\":\"t2\"}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"x\"}]}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(result.breakpoints()).isEqualTo(2);
        assertThat(CacheBreakpointInjector.countCacheControls(objectMapper.readTree(result.body()))).isEqualTo(4);
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("4 existing breakpoints → no injection, original bytes forwarded")
    void existingFourSkipsInjection() {
        String json = "{\"system\":[{\"type\":\"text\",\"text\":\"s1\",\"cache_control\":{\"type\":\"ephemeral\"}},"
                + "{\"type\":\"text\",\"text\":\"s2\",\"cache_control\":{\"type\":\"ephemeral\"}}],"
                + "\"tools\":[{\"name\":\"t\",\"cache_control\":{\"type\":\"ephemeral\"}}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"x\","
                + "\"cache_control\":{\"type\":\"ephemeral\"}}]}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.SKIPPED);
        assertThat(result.body()).isSameAs(body);
        assertThat(result.insertions()).isEmpty();
    }

    @Test
    @DisplayName("a target that already has a marker is skipped and the next position is used")
    void markerAtTargetFallsThroughToNextPosition() {
        String json = "{\"tools\":[{\"name\":\"t\",\"cache_control\":{\"type\":\"ephemeral\"}}],"
                + "\"system\":[{\"type\":\"text\",\"text\":\"s1\"},{\"type\":\"text\",\"text\":\"s2\"}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"x\"}]}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        JsonNode root = objectMapper.readTree(result.body());
        // The tool is untouched (still exactly one marker there)…
        assertThat(root.get("tools").get(0).get("cache_control").get("type").asText()).isEqualTo("ephemeral");
        // …and the two later positions were used.
        assertThat(root.get("system").get(1).has("cache_control")).isTrue();
        assertThat(root.get("messages").get(0).get("content").get(0).has("cache_control")).isTrue();
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("a string system is not converted; other positions may still be injected")
    void stringSystemIsSkippedNotConverted() {
        String json = "{\"system\":\"be nice\",\"tools\":[{\"name\":\"t\"}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"x\"}]}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        JsonNode root = objectMapper.readTree(result.body());
        assertThat(root.get("system").isTextual()).isTrue();
        assertThat(root.get("system").asText()).isEqualTo("be nice");
        assertThat(root.get("tools").get(0).has("cache_control")).isTrue();
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("string messages[].content is skipped, never converted")
    void stringContentIsSkipped() {
        byte[] body = bytes("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.SKIPPED);
        assertThat(result.body()).isSameAs(body);
    }

    @Test
    @DisplayName("empty tools / empty messages / empty content are not injected into")
    void emptyContainersAreSkipped() {
        for (String json : List.of("{\"tools\":[],\"messages\":[]}", "{\"messages\":[]}",
                "{\"tools\":[],\"system\":[]}", "{\"messages\":[{\"role\":\"user\",\"content\":[]}]}")) {
            byte[] body = bytes(json);
            CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);
            assertThat(result.outcome()).as(json).isEqualTo(CacheInjectionOutcome.SKIPPED);
            assertThat(result.body()).as(json).isSameAs(body);
        }
    }

    @Test
    @DisplayName("an empty target object takes the comma-free marker so the JSON stays valid")
    void emptyObjectGetsCommaFreeMarker() {
        byte[] body = bytes("{\"tools\":[{}]}");

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        JsonNode root = objectMapper.readTree(result.body());
        assertThat(root.get("tools").get(0).get("cache_control").get("type").asText()).isEqualTo("ephemeral");
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("malformed JSON, non-UTF-8 bytes and over-deep nesting never throw and forward untouched")
    void unparseableBodiesAreSkippedSafely() {
        byte[] malformed = bytes("{\"messages\":[");
        assertSkippedUntouched(malformed);

        byte[] nonUtf8 = new byte[]{'{', '"', 'm', '"', ':', '"', (byte) 0xFF, (byte) 0xFE, '"', '}'};
        assertSkippedUntouched(nonUtf8);

        StringBuilder deep = new StringBuilder("{\"x\":");
        deep.append("[".repeat(1500)).append("]".repeat(1500)).append("}");
        assertSkippedUntouched(bytes(deep.toString()));

        assertSkippedUntouched(bytes("[]"));
        assertSkippedUntouched(bytes("null"));
    }

    @Test
    @DisplayName("preserves formatting and key order byte-for-byte (B1 red-proof target)")
    void preservesFormattingAndKeyOrder() {
        // Deliberately pretty-printed: a parse-and-reserialize implementation
        // (B2) would collapse this whitespace and change every byte between the
        // inserted markers, which is exactly what this assertion catches.
        String json = """
                {
                  "model" : "m",
                  "tools" : [
                    { "name" : "t", "input_schema" : { "type" : "object" } }
                  ],
                  "system" : [ { "type" : "text", "text" : "s1" } ],
                  "messages" : [
                    { "role" : "user", "content" : [ { "type" : "text", "text" : "hi" } ] }
                  ]
                }""";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(result.breakpoints()).isEqualTo(3);
        assertByteFidelity(body, result);
        // Key order is untouched: tools still precede system, which precedes
        // messages, exactly as the client wrote them.
        int tools = text(result.body()).indexOf("\"tools\"");
        int system = text(result.body()).indexOf("\"system\"");
        int messages = text(result.body()).indexOf("\"messages\"");
        assertThat(tools).isLessThan(system);
        assertThat(system).isLessThan(messages);
    }

    @Test
    @DisplayName("the original byte array is never mutated")
    void inputIsNotMutated() {
        byte[] body = bytes("{\"tools\":[{\"name\":\"t\"}],\"messages\":[]}");
        byte[] copy = body.clone();

        injector.inject(PATH, ON, body);

        assertThat(body).isEqualTo(copy);
    }

    @Test
    @DisplayName("metrics count injected and skipped only; disabled/not-applicable stay zero")
    void metricsCountOnlyEnabledDecisions() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CacheInjectionMetrics metrics = new CacheInjectionMetrics(registry);

        metrics.record(CacheInjectionOutcome.DISABLED);
        metrics.record(CacheInjectionOutcome.NOT_APPLICABLE);
        assertThat(registry.find("miqrokey_gateway_cache_injection_total").tag("outcome", "injected").counter().count())
                .isZero();
        assertThat(registry.find("miqrokey_gateway_cache_injection_total").tag("outcome", "skipped").counter().count())
                .isZero();

        metrics.record(CacheInjectionOutcome.INJECTED);
        metrics.record(CacheInjectionOutcome.SKIPPED);
        metrics.record(CacheInjectionOutcome.SKIPPED);
        assertThat(registry.find("miqrokey_gateway_cache_injection_total").tag("outcome", "injected").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.find("miqrokey_gateway_cache_injection_total").tag("outcome", "skipped").counter().count())
                .isEqualTo(2.0);
    }

    // -------------------------------------------------------------------

    private void assertSkippedUntouched(byte[] body) {
        CacheBreakpointInjector.Result result = injector.inject(PATH, ON, body);
        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.SKIPPED);
        assertThat(result.body()).isSameAs(body);
        assertThat(result.insertions()).isEmpty();
    }

    @Test
    @DisplayName("ADR-0031 D4-b: BREAKPOINTS_1H injects 1h TTL markers on array tools/system/messages")
    void breakpoints1hInjectsOneHourTtlMarkers() {
        String json = "{\"model\":\"claude-sonnet-4-5\",\"system\":[{\"type\":\"text\",\"text\":\"s1\"}],"
                + "\"tools\":[{\"name\":\"t1\"}],"
                + "\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, "BREAKPOINTS_1H", body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(result.breakpoints()).isEqualTo(3);
        JsonNode root = objectMapper.readTree(result.body());
        assertThat(root.get("tools").get(0).get("cache_control").get("ttl").asText()).isEqualTo("1h");
        assertThat(root.get("system").get(0).get("cache_control").get("ttl").asText()).isEqualTo("1h");
        assertThat(root.get("messages").get(0).get("content").get(0).get("cache_control").get("ttl").asText())
                .isEqualTo("1h");
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("ADR-0031 D4-b: BREAKPOINTS_1H wraps non-empty string system into a single 1h block with exact byte fidelity")
    void breakpoints1hWrapsStringSystemWithByteFidelity() {
        String json = "{\"model\":\"claude-sonnet-4-5\"," + "\"system\":\"You are a \\\"coding\\\" agent — 中文提示词\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        byte[] body = bytes(json);

        CacheBreakpointInjector.Result result = injector.inject(PATH, "BREAKPOINTS_1H", body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(result.breakpoints()).isEqualTo(1);
        assertThat(result.insertions()).hasSize(2);
        JsonNode root = objectMapper.readTree(result.body());
        JsonNode sys = root.get("system");
        assertThat(sys.isArray()).isTrue();
        assertThat(sys).hasSize(1);
        assertThat(sys.get(0).get("type").asText()).isEqualTo("text");
        assertThat(sys.get(0).get("text").asText()).isEqualTo("You are a \"coding\" agent — 中文提示词");
        assertThat(sys.get(0).get("cache_control").get("type").asText()).isEqualTo("ephemeral");
        assertThat(sys.get(0).get("cache_control").get("ttl").asText()).isEqualTo("1h");
        assertByteFidelity(body, result);
    }

    @Test
    @DisplayName("ADR-0031 D4-b: BREAKPOINTS_1H skips empty string system without rewriting")
    void breakpoints1hSkipsEmptyStringSystem() {
        byte[] body = bytes("{\"model\":\"m\",\"system\":\"\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        CacheBreakpointInjector.Result result = injector.inject(PATH, "BREAKPOINTS_1H", body);

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.SKIPPED);
        assertThat(result.body()).isSameAs(body);
    }

    @Test
    @DisplayName("ADR-0031 D4-a: OPENAI_CACHE_KEY injects deterministic opaque prompt_cache_key on OpenAI paths")
    void openAiCacheKeyInjectsDeterministicOpaqueKey() {
        UUID tenantId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID keyId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        byte[] body = bytes("{\"model\":\"gpt-5\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        CacheBreakpointInjector.Result r1 = injector.inject("/v1/chat/completions", "OPENAI_CACHE_KEY", body, tenantId,
                keyId, "sess-alpha");
        CacheBreakpointInjector.Result r2 = injector.inject("/v1/responses", "OPENAI_CACHE_KEY", body, tenantId, keyId,
                "sess-alpha");
        CacheBreakpointInjector.Result rOtherSession = injector.inject("/v1/chat/completions", "OPENAI_CACHE_KEY", body,
                tenantId, keyId, "sess-beta");

        assertThat(r1.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(r2.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        String key1 = objectMapper.readTree(r1.body()).get("prompt_cache_key").asText();
        String key2 = objectMapper.readTree(r2.body()).get("prompt_cache_key").asText();
        String keyBeta = objectMapper.readTree(rOtherSession.body()).get("prompt_cache_key").asText();
        assertThat(key1).startsWith("mqk_").hasSize(36);
        assertThat(key1).doesNotContain("sess-alpha").doesNotContain(tenantId.toString());
        assertThat(key1).isEqualTo(key2);
        assertThat(key1).isNotEqualTo(keyBeta);
        assertByteFidelity(body, r1);
        assertByteFidelity(body, r2);

        // Not applicable on /v1/messages or Gemini.
        assertThat(injector.inject(PATH, "OPENAI_CACHE_KEY", body, tenantId, keyId, "sess-alpha").outcome())
                .isEqualTo(CacheInjectionOutcome.NOT_APPLICABLE);
    }

    @Test
    @DisplayName("ADR-0031 D4-a: caller-supplied prompt_cache_key is preserved untouched")
    void openAiCacheKeyDoesNotOverwriteCallerKey() {
        byte[] body = bytes("{\"model\":\"gpt-5\",\"prompt_cache_key\":\"caller-owned-key\",\"messages\":[]}");

        CacheBreakpointInjector.Result result = injector.inject("/v1/chat/completions", "OPENAI_CACHE_KEY", body,
                UUID.randomUUID(), UUID.randomUUID(), "sess-1");

        assertThat(result.outcome()).isEqualTo(CacheInjectionOutcome.SKIPPED);
        assertThat(result.body()).isSameAs(body);
    }

    @Test
    @DisplayName("ADR-0031 D4: FULL_1H orchestrates both Anthropic 1h and OpenAI prompt_cache_key")
    void full1hAppliesToBothAnthropicAndOpenAi() {
        UUID tenantId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        byte[] anthropicBody = bytes("{\"model\":\"claude-sonnet-4-5\",\"system\":\"sys prompt\",\"messages\":[]}");
        byte[] openAiBody = bytes("{\"model\":\"gpt-5\",\"messages\":[]}");

        CacheBreakpointInjector.Result a = injector.inject(PATH, "FULL_1H", anthropicBody, tenantId, keyId, "s1");
        CacheBreakpointInjector.Result o = injector.inject("/v1/chat/completions", "FULL_1H", openAiBody, tenantId,
                keyId, "s1");
        CacheBreakpointInjector.Result g = injector.inject("/v1beta/models/gemini-2.5-pro:generateContent", "FULL_1H",
                openAiBody, tenantId, keyId, "s1");

        assertThat(a.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(objectMapper.readTree(a.body()).get("system").get(0).get("cache_control").get("ttl").asText())
                .isEqualTo("1h");
        assertByteFidelity(anthropicBody, a);

        assertThat(o.outcome()).isEqualTo(CacheInjectionOutcome.INJECTED);
        assertThat(objectMapper.readTree(o.body()).get("prompt_cache_key").asText()).startsWith("mqk_");
        assertByteFidelity(openAiBody, o);

        assertThat(g.outcome()).isEqualTo(CacheInjectionOutcome.NOT_APPLICABLE);
        assertThat(g.body()).isSameAs(openAiBody);
    }

    /**
     * The B1 proof: the returned body minus the recorded insertions is exactly the
     * original byte sequence — every other byte, including whitespace and key
     * order, is untouched.
     */
    private static void assertByteFidelity(byte[] original, CacheBreakpointInjector.Result result) {
        assertThat(result.body()).isNotSameAs(original);
        int expectedLength = original.length
                + result.insertions().stream().mapToInt(CacheBreakpointInjector.Insertion::length).sum();
        assertThat(result.body()).as("B1 output must be the original bytes plus the recorded insertions")
                .hasSize(expectedLength);
        byte[] reconstructed = removeInsertions(result.body(), result.insertions());
        assertThat(reconstructed).isEqualTo(original);
    }

    private static byte[] removeInsertions(byte[] injected, List<CacheBreakpointInjector.Insertion> insertions) {
        List<CacheBreakpointInjector.Insertion> ordered = new ArrayList<>(insertions);
        ordered.sort(Comparator.comparingInt(CacheBreakpointInjector.Insertion::offset));
        // Map each original offset to its position in the injected body by adding
        // the lengths of all insertions that precede it.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int source = 0;
        int shift = 0;
        for (CacheBreakpointInjector.Insertion insertion : ordered) {
            int injectedOffset = insertion.offset() + shift;
            int copied = injectedOffset - source;
            out.write(injected, source, copied);
            source = injectedOffset + insertion.length();
            shift += insertion.length();
        }
        out.write(injected, source, injected.length - source);
        return out.toByteArray();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.UTF_8);
    }
}
