package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.spi.ProtocolFamily;

import java.util.Set;

/**
 * Maps an inbound wire protocol family to the capability a provider product
 * must declare in {@code provider_products.supported_wire_protocols}.
 *
 * <p>
 * The Gateway is a transparent proxy: it never converts between protocol
 * families, so a product that cannot speak the inbound family would only fail
 * at the upstream with an opaque 4xx after the request was parsed and
 * forwarded. This gate rejects that request before the body is read.
 * </p>
 *
 * <p>
 * Rule table (deliberately not requiring
 * {@link ProtocolFamily#OPENAI_RESPONSES}: no catalog product declares it,
 * while every OpenAI-capable product declares
 * {@link ProtocolFamily#OPENAI_COMPATIBLE}):
 * </p>
 *
 * <pre>
 * inbound ANTHROPIC_MESSAGES                       -&gt; declared ANTHROPIC_MESSAGES
 * inbound OPENAI_CHAT_COMPLETIONS / OPENAI_RESPONSES / OPENAI_COMPATIBLE
 *                                                  -&gt; declared OPENAI_COMPATIBLE
 * inbound GEMINI_GENERATE_CONTENT                  -&gt; declared GEMINI_GENERATE_CONTENT
 * inbound VENDOR_NATIVE                            -&gt; declared VENDOR_NATIVE
 * </pre>
 *
 * <p>
 * An empty (or null) declaration means "unknown", not "supports nothing": the
 * column defaults to {@code '[]'} and products created before this check may
 * never have filled it, so every family is allowed for them.
 * </p>
 */
final class ProtocolSupport {

    private ProtocolSupport() {
    }

    /**
     * Whether a product declaring {@code declared} can serve an inbound request of
     * family {@code inbound}. Empty/unknown declarations allow every family.
     */
    static boolean supports(Set<String> declared, ProtocolFamily inbound) {
        if (declared == null || declared.isEmpty()) {
            return true;
        }
        return switch (inbound) {
            case ANTHROPIC_MESSAGES -> declared.contains(ProtocolFamily.ANTHROPIC_MESSAGES.name());
            case OPENAI_CHAT_COMPLETIONS, OPENAI_RESPONSES, OPENAI_COMPATIBLE ->
                declared.contains(ProtocolFamily.OPENAI_COMPATIBLE.name());
            case GEMINI_GENERATE_CONTENT -> declared.contains(ProtocolFamily.GEMINI_GENERATE_CONTENT.name());
            case VENDOR_NATIVE -> declared.contains(ProtocolFamily.VENDOR_NATIVE.name());
        };
    }
}
