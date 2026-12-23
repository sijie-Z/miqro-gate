package com.miqroera.miqrokey.gateway.proxy;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

/**
 * Bounded, streaming JSON prefix scanner for ADR-0031 D5 Path B (large-body
 * zero-copy passthrough).
 *
 * <p>
 * Scans only top-level ({@code depth == 1}) {@code "model"} (textual) and
 * {@code "stream"} (boolean) properties from a prefix window of a JSON object
 * without building a DOM tree and without requiring the rest of the document to
 * be present. Ignores any nested {@code "model"} / {@code "stream"} keys inside
 * {@code messages[]}, {@code tools[]}, or sub-objects.
 * </p>
 */
public final class StreamingPrefixInspector {

    private static final JsonFactory JSON_FACTORY = new JsonFactory();

    public record PrefixMeta(String model, boolean stream) {
        public static final PrefixMeta EMPTY = new PrefixMeta(null, false);
    }

    private StreamingPrefixInspector() {
    }

    /**
     * Extracts top-level {@code model} and {@code stream} from {@code prefix} (at
     * most {@code maxPrefixBytes} bytes are scanned). Tolerates truncation after
     * the root object begins; malformed prefixes return whatever valid top-level
     * fields were already read (fail-closed: missing {@code model} stays
     * {@code null}).
     */
    public static PrefixMeta inspect(byte[] prefix, int maxPrefixBytes) {
        if (prefix == null || prefix.length == 0 || maxPrefixBytes <= 0) {
            return PrefixMeta.EMPTY;
        }
        int len = Math.min(prefix.length, maxPrefixBytes);
        String model = null;
        Boolean stream = null;
        int depth = 0;
        String currentField = null;

        try (JsonParser parser = JSON_FACTORY.createParser(prefix, 0, len)) {
            while (true) {
                JsonToken token = parser.nextToken();
                if (token == null) {
                    break;
                }
                switch (token) {
                    case START_OBJECT, START_ARRAY -> {
                        if (depth == 1) {
                            currentField = null;
                        }
                        depth++;
                    }
                    case END_OBJECT, END_ARRAY -> {
                        depth--;
                        if (depth <= 0) {
                            return new PrefixMeta(model, Boolean.TRUE.equals(stream));
                        }
                        if (depth == 1) {
                            currentField = null;
                        }
                    }
                    case PROPERTY_NAME -> {
                        if (depth == 1) {
                            currentField = parser.currentName();
                        }
                    }
                    case VALUE_STRING -> {
                        if (depth == 1 && "model".equals(currentField)) {
                            String value = parser.getString();
                            if (value != null && !value.isBlank()) {
                                model = value;
                            }
                            currentField = null;
                        } else if (depth == 1) {
                            currentField = null;
                        }
                    }
                    case VALUE_TRUE, VALUE_FALSE -> {
                        if (depth == 1 && "stream".equals(currentField)) {
                            stream = (token == JsonToken.VALUE_TRUE);
                            currentField = null;
                        } else if (depth == 1) {
                            currentField = null;
                        }
                    }
                    default -> {
                        if (depth == 1) {
                            currentField = null;
                        }
                    }
                }
                if (model != null && stream != null) {
                    return new PrefixMeta(model, stream);
                }
            }
        } catch (JacksonException ignored) {
            // Expected when the JSON document is truncated at the prefix boundary
            // or malformed; return only what was cleanly parsed before the failure.
        }
        return new PrefixMeta(model, Boolean.TRUE.equals(stream));
    }
}
