package com.miqroera.miqrokey.gateway.proxy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.miqroera.miqrokey.gateway.vkey.AuthFailureException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Error-envelope JSON validity with hostile model names (#447): control
 * characters must be escaped, not passed through raw.
 */
@DisplayName("ErrorEnvelopes")
class ErrorEnvelopesTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("control characters in a message keep the envelope valid JSON (#447)")
    void controlCharactersAreEscaped() throws Exception {
        String message = "Model 'a\nb\tc\rd' is not allowed";
        String body = ErrorEnvelopes.body(new AuthFailureException(HttpStatus.FORBIDDEN, "model_not_allowed", message),
                "/v1/messages");

        JsonNode parsed = objectMapper.readTree(body);
        assertThat(parsed.path("error").path("message").asText()).isEqualTo(message);
        assertThat(parsed.path("error").path("type").asText()).isEqualTo("model_not_allowed");
    }

    @Test
    @DisplayName("every control character in a message keeps the envelope valid JSON (#866)")
    void allControlCharactersAreEscaped() throws Exception {
        // RFC 8259 §7: U+0000–U+001F MUST be escaped inside a JSON string. The
        // model name is client-supplied, and a JSON unicode escape such as the
        // one for backspace decodes to a raw control character that reaches
        // envelope — escaping only \n \r \t leaves the rest unparseable.
        for (int codePoint = 0x00; codePoint <= 0x1F; codePoint++) {
            String message = "Model 'denied" + (char) codePoint + "model' is not allowed";
            String body = ErrorEnvelopes.body(
                    new AuthFailureException(HttpStatus.FORBIDDEN, "model_not_allowed", message),
                    "/v1/chat/completions");

            JsonNode parsed = objectMapper.readTree(body);
            assertThat(parsed.path("error").path("message").asText()).as("message round-trip for U+%04X", codePoint)
                    .isEqualTo(message);
        }
    }

    @Test
    @DisplayName("a recognized Gemini path uses the Google shape (numeric code + status string)")
    void geminiPathUsesGoogleShape() throws Exception {
        Map<Integer, String> statuses = Map.of(400, "INVALID_REQUEST", 401, "UNAUTHENTICATED", 403,
                "PERMISSION_DENIED", 404, "NOT_FOUND", 405, "METHOD_NOT_ALLOWED", 429, "RESOURCE_EXHAUSTED", 500,
                "INTERNAL", 502, "UNAVAILABLE");

        for (Map.Entry<Integer, String> entry : statuses.entrySet()) {
            String body = ErrorEnvelopes.body(
                    new AuthFailureException(HttpStatus.valueOf(entry.getKey()), "stable_code", "message"),
                    "/v1beta/models/gemini-2.5-pro:generateContent");

            JsonNode parsed = objectMapper.readTree(body);
            assertThat(parsed.path("error").path("code").asInt()).isEqualTo(entry.getKey());
            assertThat(parsed.path("error").path("status").asText()).isEqualTo(entry.getValue());
            assertThat(parsed.path("error").path("message").asText()).isEqualTo("message");
            // The Google shape has no "type" member, and the internal code is not
            // leaked as the status.
            assertThat(parsed.path("error").has("type")).isFalse();
        }
    }

    @Test
    @DisplayName("non-Gemini paths keep the pre-existing Anthropic/OpenAI shapes")
    void nonGeminiPathsKeepExistingShapes() {
        assertThat(ErrorEnvelopes.body(new AuthFailureException(HttpStatus.NOT_FOUND, "unsupported_path", "m"),
                "/v1/unknown-path")).isEqualTo("{\"error\":{\"type\":\"unsupported_path\",\"message\":\"m\"}}");

        // Paths that look like Gemini but are not one of the two recognized
        // shapes must not get the Google envelope.
        assertThat(ErrorEnvelopes.body(new AuthFailureException(HttpStatus.NOT_FOUND, "unsupported_path", "m"),
                "/v1beta/models/foo:countTokens"))
                .isEqualTo("{\"error\":{\"type\":\"unsupported_path\",\"message\":\"m\"}}");
        assertThat(ErrorEnvelopes.body(new AuthFailureException(HttpStatus.NOT_FOUND, "unsupported_path", "m"),
                "/v1beta/openai/chat/completions"))
                .isEqualTo("{\"error\":{\"type\":\"unsupported_path\",\"message\":\"m\"}}");

        assertThat(ErrorEnvelopes.body(new AuthFailureException(HttpStatus.BAD_REQUEST, "PROTOCOL_MISMATCH", "m"),
                "/v1/messages"))
                .isEqualTo("{\"type\":\"error\",\"error\":{\"type\":\"PROTOCOL_MISMATCH\",\"message\":\"m\"}}");
        assertThat(ErrorEnvelopes.body(new AuthFailureException(HttpStatus.BAD_REQUEST, "PROTOCOL_MISMATCH", "m"),
                "/v1/chat/completions"))
                .isEqualTo("{\"error\":{\"type\":\"PROTOCOL_MISMATCH\",\"message\":\"m\"}}");
    }

    @Test
    @DisplayName("the Gemini envelope escapes control characters like the other shapes")
    void geminiEnvelopeEscapesControlCharacters() throws Exception {
        String message = "Model 'a\nb\tc\rd' is not allowed";
        String body = ErrorEnvelopes.body(new AuthFailureException(HttpStatus.BAD_REQUEST, "stable_code", message),
                "/v1beta/models/gemini-2.5-pro:streamGenerateContent");

        JsonNode parsed = objectMapper.readTree(body);
        assertThat(parsed.path("error").path("message").asText()).isEqualTo(message);
        assertThat(parsed.path("error").path("status").asText()).isEqualTo("INVALID_REQUEST");
    }
}
