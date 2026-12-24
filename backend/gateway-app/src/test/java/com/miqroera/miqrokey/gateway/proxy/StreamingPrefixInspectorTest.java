package com.miqroera.miqrokey.gateway.proxy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for ADR-0031 D5 {@link StreamingPrefixInspector}: verifies
 * top-level extraction on truncated JSON prefixes, ignoring nested
 * {@code model}/{@code stream} fields, and fail-closed behavior on missing or
 * malformed prefixes.
 */
@DisplayName("StreamingPrefixInspector (ADR-0031 D5)")
class StreamingPrefixInspectorTest {

    @Test
    void extractsTopLevelModelAndStreamFromTruncatedPrefix() {
        String truncated = """
                {"model":"gpt-4o-mini","stream":true,"messages":[{"role":"user","content":"very long text""";
        byte[] bytes = truncated.getBytes(StandardCharsets.UTF_8);

        StreamingPrefixInspector.PrefixMeta meta = StreamingPrefixInspector.inspect(bytes, bytes.length);

        assertThat(meta.model()).isEqualTo("gpt-4o-mini");
        assertThat(meta.stream()).isTrue();
    }

    @Test
    void ignoresNestedModelAndStreamInsideMessagesAndTools() {
        String truncated = """
                {"messages":[{"role":"user","content":"hi","model":"evil-model","stream":true}],"tools":[{"name":"t"}],"model":"gpt-4o-mini","stream":false,"extra":"truncated""";
        byte[] bytes = truncated.getBytes(StandardCharsets.UTF_8);

        StreamingPrefixInspector.PrefixMeta meta = StreamingPrefixInspector.inspect(bytes, bytes.length);

        assertThat(meta.model()).isEqualTo("gpt-4o-mini");
        assertThat(meta.stream()).isFalse();
    }

    @Test
    void failsClosedWhenModelMissingOrOutsidePrefixWindow() {
        String nestedOnly = """
                {"messages":[{"role":"user","model":"evil-model"}],"max_tokens":100""";
        assertThat(StreamingPrefixInspector.inspect(nestedOnly.getBytes(StandardCharsets.UTF_8), 64_000).model())
                .isNull();

        String malformed = "{not valid json";
        assertThat(StreamingPrefixInspector.inspect(malformed.getBytes(StandardCharsets.UTF_8), 64_000).model())
                .isNull();

        assertThat(StreamingPrefixInspector.inspect(new byte[0], 64_000))
                .isEqualTo(StreamingPrefixInspector.PrefixMeta.EMPTY);
    }

    @Test
    void respectsMaxPrefixBytesBound() {
        String payload = "{\"padding\":\"" + "a".repeat(200) + "\",\"model\":\"gpt-4o-mini\"}";
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);

        assertThat(StreamingPrefixInspector.inspect(bytes, 64).model()).isNull();
        assertThat(StreamingPrefixInspector.inspect(bytes, bytes.length).model()).isEqualTo("gpt-4o-mini");
    }
}
