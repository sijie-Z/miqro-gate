package com.miqroera.miqrokey.gateway.proxy;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A recognized Google Gemini {@code generateContent} inbound path: the model id
 * followed by the action suffix.
 *
 * <p>
 * Only the two official shapes are recognized, on {@code v1beta} only (ADR-0030
 * D2; the {@code v1} question is still open, ADR-0030 Q2):
 * </p>
 *
 * <pre>
 * /v1beta/models/{model}:generateContent
 * /v1beta/models/{model}:streamGenerateContent
 * </pre>
 *
 * <p>
 * This is a declaration of what the Gateway is willing to recognize, not a
 * route: parsing never constructs an upstream URL, and the model segment is
 * bounded (length and character set) before it can reach any log or audit field
 * (ADR-0030 D4). The caller decides what an unrecognized path means.
 * </p>
 *
 * @param model
 *            the model id taken from the path (never used to build a target)
 * @param streaming
 *            whether the action suffix is {@code streamGenerateContent}
 */
record GeminiPath(String model, boolean streaming) {

    /** Literal action suffix → streaming flag. */
    private static final String STREAM_ACTION = "streamGenerateContent";

    private static final Pattern SHAPE = Pattern
            .compile("^/v1beta/models/([^/:]+):(generateContent|streamGenerateContent)$");

    /**
     * The model segment is client-supplied path text. Bounds match the existing
     * {@code bounded} posture for identifiers of this kind.
     */
    private static final int MAX_MODEL_LENGTH = 128;

    /**
     * Parses one request path (query string already excluded by the caller).
     *
     * @return the recognized path, or {@link Optional#empty()} for anything else —
     *         the caller decides between 404 and 405. Never throws.
     */
    static Optional<GeminiPath> parse(String path) {
        if (path == null) {
            return Optional.empty();
        }
        Matcher matcher = SHAPE.matcher(path);
        if (!matcher.matches() || !hasValidModel(matcher.group(1))) {
            return Optional.empty();
        }
        return Optional.of(new GeminiPath(matcher.group(1), STREAM_ACTION.equals(matcher.group(2))));
    }

    private static boolean hasValidModel(String model) {
        // The pattern already requires a non-empty segment without '/' or ':';
        // these are the additional bounds from ADR-0030 D4.
        if (model.length() > MAX_MODEL_LENGTH) {
            return false;
        }
        for (int i = 0; i < model.length(); i++) {
            char c = model.charAt(i);
            boolean valid = c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '_'
                    || c == '-';
            if (!valid) {
                return false;
            }
        }
        return true;
    }
}
