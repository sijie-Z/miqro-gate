package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.spi.ProtocolFamily;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The matching table between an inbound wire protocol family and the
 * declaration a product must carry. Kept as a pure function so the table itself
 * can be tested without the gateway.
 */
@DisplayName("ProtocolSupport matching table")
class ProtocolSupportTest {

    @Test
    @DisplayName("an empty or null declaration allows every inbound family (unknown, not unsupported)")
    void emptyDeclarationAllowsEverything() {
        for (ProtocolFamily inbound : ProtocolFamily.values()) {
            assertThat(ProtocolSupport.supports(Set.of(), inbound)).isTrue();
            assertThat(ProtocolSupport.supports(null, inbound)).isTrue();
        }
    }

    @Test
    @DisplayName("Anthropic inbound requires ANTHROPIC_MESSAGES, not merely an OpenAI-compatible declaration")
    void anthropicInboundRequiresAnthropicDeclaration() {
        assertThat(ProtocolSupport.supports(Set.of("ANTHROPIC_MESSAGES"), ProtocolFamily.ANTHROPIC_MESSAGES)).isTrue();
        assertThat(ProtocolSupport.supports(Set.of("OPENAI_COMPATIBLE"), ProtocolFamily.ANTHROPIC_MESSAGES)).isFalse();
        assertThat(ProtocolSupport.supports(Set.of("VENDOR_NATIVE"), ProtocolFamily.ANTHROPIC_MESSAGES)).isFalse();
    }

    @Test
    @DisplayName("OpenAI inbound families require OPENAI_COMPATIBLE — never OPENAI_RESPONSES")
    void openAiInboundRequiresOpenAiCompatibleDeclaration() {
        assertThat(ProtocolSupport.supports(Set.of("OPENAI_COMPATIBLE"), ProtocolFamily.OPENAI_CHAT_COMPLETIONS))
                .isTrue();
        assertThat(ProtocolSupport.supports(Set.of("OPENAI_COMPATIBLE"), ProtocolFamily.OPENAI_RESPONSES)).isTrue();
        assertThat(ProtocolSupport.supports(Set.of("OPENAI_COMPATIBLE"), ProtocolFamily.OPENAI_COMPATIBLE)).isTrue();
        // No catalog product declares OPENAI_RESPONSES: it must not be the required
        // value.
        assertThat(ProtocolSupport.supports(Set.of("OPENAI_RESPONSES"), ProtocolFamily.OPENAI_RESPONSES)).isFalse();
        assertThat(ProtocolSupport.supports(Set.of("ANTHROPIC_MESSAGES"), ProtocolFamily.OPENAI_CHAT_COMPLETIONS))
                .isFalse();
    }
}
