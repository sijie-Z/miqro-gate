package com.miqroera.miqrokey.gateway.proxy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Path matcher for the Gemini {@code generateContent} family (ADR-0030 D2/D4).
 * Pure parsing: what the Gateway is willing to recognize, never a route.
 */
@DisplayName("GeminiPath matcher")
class GeminiPathTest {

    @Test
    @DisplayName("recognizes the two official non-streaming / streaming shapes")
    void recognizesOfficialShapes() {
        Optional<GeminiPath> nonStreaming = GeminiPath.parse("/v1beta/models/gemini-2.5-pro:generateContent");
        assertThat(nonStreaming).isPresent();
        assertThat(nonStreaming.orElseThrow().model()).isEqualTo("gemini-2.5-pro");
        assertThat(nonStreaming.orElseThrow().streaming()).isFalse();

        Optional<GeminiPath> streaming = GeminiPath
                .parse("/v1beta/models/gemini-2.5-pro:streamGenerateContent");
        assertThat(streaming).isPresent();
        assertThat(streaming.orElseThrow().model()).isEqualTo("gemini-2.5-pro");
        assertThat(streaming.orElseThrow().streaming()).isTrue();
    }

    @Test
    @DisplayName("accepts the documented model character set and the 128-char boundary")
    void acceptsModelCharsetAndLengthBoundary() {
        assertThat(GeminiPath.parse("/v1beta/models/gemini-2.5-pro_001:generateContent")).isPresent();

        String maxModel = "a".repeat(128);
        assertThat(GeminiPath.parse("/v1beta/models/" + maxModel + ":generateContent")).isPresent();
    }

    @Test
    @DisplayName("rejects a model longer than 128 characters")
    void rejectsModelOverLengthBoundary() {
        String tooLong = "a".repeat(129);
        assertThat(GeminiPath.parse("/v1beta/models/" + tooLong + ":generateContent")).isEmpty();
    }

    @Test
    @DisplayName("rejects anything that is not exactly one of the two official shapes")
    void rejectsNonOfficialShapes() {
        List<String> rejected = List.of(
                // Unknown action suffix (countTokens is a real Google endpoint, not ours).
                "/v1beta/models/foo:countTokens",
                // Empty model segment.
                "/v1beta/models/:generateContent",
                // Path separator inside the model segment.
                "/v1beta/models/a/b:generateContent",
                // A second colon inside the model segment.
                "/v1beta/models/a:b:generateContent",
                // ADR-0030 D2: v1beta only; v1 is still an open question (Q2).
                "/v1/models/gemini-2.5-pro:generateContent",
                // Trailing slash: not the official shape.
                "/v1beta/models/gemini-2.5-pro:generateContent/",
                // Missing action suffix.
                "/v1beta/models/gemini-2.5-pro",
                // Case-sensitive action suffix.
                "/v1beta/models/gemini-2.5-pro:GenerateContent",
                // Characters outside [A-Za-z0-9._-].
                "/v1beta/models/gemini 2.5:generateContent",
                "/v1beta/models/gemini%202.5:generateContent",
                "/v1beta/models/gemini@2.5:generateContent",
                "/v1beta/models/a" + (char) 0 + "b:generateContent",
                "/v1beta/models/a\nb:generateContent",
                // Different collection ("models" is part of the shape).
                "/v1beta/model/gemini-2.5-pro:generateContent",
                // Extra path segments after the action.
                "/v1beta/models/gemini-2.5-pro:generateContent/extra");
        for (String path : rejected) {
            assertThat(GeminiPath.parse(path)).as("rejected: %s", path).isEmpty();
        }
    }

    @Test
    @DisplayName("a null path is simply not a Gemini path")
    void rejectsNullPath() {
        assertThat(GeminiPath.parse(null)).isEmpty();
    }
}
