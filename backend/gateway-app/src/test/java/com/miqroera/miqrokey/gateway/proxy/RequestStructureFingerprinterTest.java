package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.domain.usage.CacheBustFingerprints;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for ADR-0031 D3 {@link RequestStructureFingerprinter}: verifies
 * 8-byte irreversible outputs, JSON key-order invariance, normal turn-append
 * prefix stability vs rewrite detection, and zero plaintext exposure.
 */
@DisplayName("RequestStructureFingerprinter (ADR-0031 D3)")
class RequestStructureFingerprinterTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void computesFourEightByteHashesInvariantToObjectKeyOrder() {
        JsonNode a = mapper.readTree(
                """
                        {"model":"claude-sonnet-4-6","temperature":0,"system":"secret-system-prompt",
                         "tools":[{"name":"ls","description":"list","input_schema":{"b":2,"a":1}}],
                         "messages":[{"role":"user","content":"hi"},{"role":"assistant","content":"ok"},{"role":"user","content":"next"}]}
                        """);
        JsonNode b = mapper.readTree(
                """
                        {"tools":[{"input_schema":{"a":1,"b":2},"description":"list","name":"ls"}],
                         "messages":[{"content":"hi","role":"user"},{"content":"ok","role":"assistant"},{"content":"next","role":"user"}],
                         "system":"secret-system-prompt","temperature":0,"model":"claude-sonnet-4-6"}
                        """);

        CacheBustFingerprints fa = RequestStructureFingerprinter.compute(mapper, a, "claude-sonnet-4-6");
        CacheBustFingerprints fb = RequestStructureFingerprinter.compute(mapper, b, "claude-sonnet-4-6");

        assertThat(fa).isEqualTo(fb);
        assertThat(fa.toolsHash()).hasSize(8);
        assertThat(fa.systemHash()).hasSize(8);
        assertThat(fa.prefixHash()).hasSize(8);
        assertThat(fa.paramsHash()).hasSize(8);
        assertThat(fa.toString()).doesNotContain("secret-system-prompt").doesNotContain("list").doesNotContain("next");
    }

    @Test
    void isolatesToolSystemPrefixAndParamMutations() {
        CacheBustFingerprints base = fp(
                """
                        {"model":"m","temperature":0,"system":"stable",
                         "tools":[{"name":"read_file"}],
                         "messages":[{"role":"user","content":"t1"},{"role":"assistant","content":"a1"},{"role":"user","content":"t2"}]}
                        """);

        CacheBustFingerprints toolMutated = fp(
                """
                        {"model":"m","temperature":0,"system":"stable",
                         "tools":[{"name":"write_file"}],
                         "messages":[{"role":"user","content":"t1"},{"role":"assistant","content":"a1"},{"role":"user","content":"t2"}]}
                        """);
        assertThat(toolMutated.toolsHash()).isNotEqualTo(base.toolsHash());
        assertThat(toolMutated.systemHash()).isEqualTo(base.systemHash());
        assertThat(toolMutated.paramsHash()).isEqualTo(base.paramsHash());

        CacheBustFingerprints sysMutated = fp(
                """
                        {"model":"m","temperature":0,"system":"stable ts=12345",
                         "tools":[{"name":"read_file"}],
                         "messages":[{"role":"user","content":"t1"},{"role":"assistant","content":"a1"},{"role":"user","content":"t2"}]}
                        """);
        assertThat(sysMutated.systemHash()).isNotEqualTo(base.systemHash());
        assertThat(sysMutated.toolsHash()).isEqualTo(base.toolsHash());

        CacheBustFingerprints paramMutated = fp(
                """
                        {"model":"m","temperature":0.7,"system":"stable",
                         "tools":[{"name":"read_file"}],
                         "messages":[{"role":"user","content":"t1"},{"role":"assistant","content":"a1"},{"role":"user","content":"t2"}]}
                        """);
        assertThat(paramMutated.paramsHash()).isNotEqualTo(base.paramsHash());
        assertThat(paramMutated.systemHash()).isEqualTo(base.systemHash());

        // Appending a new final user turn changes prefix (since old final turn entered
        // prefix);
        // changing ONLY the final turn keeps prefix identical.
        CacheBustFingerprints samePrefixNewFinal = fp(
                """
                        {"model":"m","temperature":0,"system":"stable",
                         "tools":[{"name":"read_file"}],
                         "messages":[{"role":"user","content":"t1"},{"role":"assistant","content":"a1"},{"role":"user","content":"different-question"}]}
                        """);
        assertThat(samePrefixNewFinal.prefixHash()).isEqualTo(base.prefixHash());
    }

    @Test
    void supportsGeminiSystemInstructionAndContents() {
        CacheBustFingerprints g1 = fp("""
                {"systemInstruction":{"parts":[{"text":"gemini-sys"}]},
                 "tools":[{"functionDeclarations":[{"name":"search"}]}],
                 "contents":[{"role":"user","parts":[{"text":"hello"}]},{"role":"user","parts":[{"text":"follow-up"}]}]}
                """);
        CacheBustFingerprints g2 = fp("""
                {"systemInstruction":{"parts":[{"text":"gemini-sys"}]},
                 "tools":[{"functionDeclarations":[{"name":"search"}]}],
                 "contents":[{"role":"user","parts":[{"text":"hello"}]},{"role":"user","parts":[{"text":"other"}]}]}
                """);
        assertThat(g1.systemHash()).isEqualTo(g2.systemHash());
        assertThat(g1.toolsHash()).isEqualTo(g2.toolsHash());
        assertThat(g1.prefixHash()).isEqualTo(g2.prefixHash());
    }

    private CacheBustFingerprints fp(String json) {
        return RequestStructureFingerprinter.compute(mapper, mapper.readTree(json), "m");
    }
}
