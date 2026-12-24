package com.miqroera.miqrokey.gateway.proxy;

import com.miqroera.miqrokey.domain.usage.CacheBustFingerprints;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/**
 * Computes four irreversible 8-byte truncated SHA-256 structural fingerprints
 * in gateway memory for zero-content prompt-cache bust diagnosis (ADR-0031 D3,
 * {@code docs/security.md} §7.1).
 *
 * <p>
 * Segments:
 * <ul>
 * <li>{@code toolsHash}: canonical JSON of {@code tools} and
 * {@code tool_choice} / {@code toolConfig} (missing → empty object hash so
 * adding/removing tools flips the hash).</li>
 * <li>{@code systemHash}: canonical JSON of {@code system},
 * {@code instructions}, {@code systemInstruction}, or leading system/developer
 * messages.</li>
 * <li>{@code prefixHash}: canonical JSON of history messages/contents excluding
 * the final message (so normal next-turn appends keep comparing the prefix
 * cleanly while history rewrites flip it).</li>
 * <li>{@code paramsHash}: canonical JSON of model and key sampling parameters
 * ({@code model}, {@code temperature}, {@code top_p}, {@code top_k},
 * {@code seed}, {@code max_tokens}, {@code max_completion_tokens},
 * {@code max_output_tokens}, {@code reasoning_effort}, {@code thinking}).</li>
 * </ul>
 * Never retains, returns, or logs any request plaintext.
 * </p>
 */
public final class RequestStructureFingerprinter {

    private static final List<String> PARAM_FIELDS = List.of("model", "temperature", "top_p", "top_k", "seed",
            "max_tokens", "max_completion_tokens", "max_output_tokens", "reasoning_effort", "thinking");

    private RequestStructureFingerprinter() {
    }

    /**
     * Computes the four 8-byte structural hashes for an already-parsed JSON request
     * body. Returns {@code null} when {@code root} is null or not a JSON object.
     */
    public static CacheBustFingerprints compute(ObjectMapper objectMapper, JsonNode root, String modelName) {
        if (root == null || !root.isObject()) {
            return null;
        }
        return new CacheBustFingerprints(hashTools(objectMapper, root), hashSystem(objectMapper, root),
                hashPrefix(objectMapper, root), hashParams(objectMapper, root, modelName));
    }

    private static byte[] hashTools(ObjectMapper mapper, JsonNode root) {
        ObjectNode node = mapper.createObjectNode();
        if (root.has("tools")) {
            node.set("tools", canonicalize(mapper, root.get("tools")));
        }
        if (root.has("tool_choice")) {
            node.set("tool_choice", canonicalize(mapper, root.get("tool_choice")));
        }
        if (root.has("toolConfig")) {
            node.set("toolConfig", canonicalize(mapper, root.get("toolConfig")));
        }
        return sha256Prefix8(node.toString());
    }

    private static byte[] hashSystem(ObjectMapper mapper, JsonNode root) {
        ObjectNode node = mapper.createObjectNode();
        if (root.has("system")) {
            node.set("system", canonicalize(mapper, root.get("system")));
        }
        if (root.has("instructions")) {
            node.set("instructions", canonicalize(mapper, root.get("instructions")));
        }
        if (root.has("systemInstruction")) {
            node.set("systemInstruction", canonicalize(mapper, root.get("systemInstruction")));
        }
        JsonNode messages = root.get("messages");
        if (messages != null && messages.isArray()) {
            ArrayNode leadingSystem = mapper.createArrayNode();
            for (JsonNode msg : messages) {
                String role = msg.has("role") ? msg.get("role").asText("") : "";
                if ("system".equals(role) || "developer".equals(role)) {
                    leadingSystem.add(canonicalize(mapper, msg));
                } else {
                    break;
                }
            }
            if (!leadingSystem.isEmpty()) {
                node.set("leadingSystem", leadingSystem);
            }
        }
        return sha256Prefix8(node.toString());
    }

    private static byte[] hashPrefix(ObjectMapper mapper, JsonNode root) {
        ArrayNode prefix = mapper.createArrayNode();
        JsonNode seq = null;
        if (root.has("messages") && root.get("messages").isArray()) {
            seq = root.get("messages");
        } else if (root.has("contents") && root.get("contents").isArray()) {
            seq = root.get("contents");
        } else if (root.has("input") && root.get("input").isArray()) {
            seq = root.get("input");
        }
        if (seq != null && seq.size() > 1) {
            for (int i = 0; i < seq.size() - 1; i++) {
                prefix.add(canonicalize(mapper, seq.get(i)));
            }
        }
        return sha256Prefix8(prefix.toString());
    }

    private static byte[] hashParams(ObjectMapper mapper, JsonNode root, String modelName) {
        ObjectNode params = mapper.createObjectNode();
        if (modelName != null && !modelName.isBlank()) {
            params.put("model", modelName);
        }
        for (String field : PARAM_FIELDS) {
            if ("model".equals(field) && params.has("model")) {
                continue;
            }
            if (root.has(field)) {
                params.set(field, canonicalize(mapper, root.get(field)));
            }
        }
        return sha256Prefix8(params.toString());
    }

    private static JsonNode canonicalize(ObjectMapper mapper, JsonNode node) {
        if (node == null || node.isNull() || node.isValueNode()) {
            return node;
        }
        if (node.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            for (JsonNode item : node) {
                arr.add(canonicalize(mapper, item));
            }
            return arr;
        }
        ObjectNode sorted = mapper.createObjectNode();
        TreeSet<String> names = new TreeSet<>();
        node.propertyNames().forEach(names::add);
        for (String name : names) {
            sorted.set(name, canonicalize(mapper, node.get(name)));
        }
        return sorted;
    }

    private static byte[] sha256Prefix8(String canonical) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return Arrays.copyOf(digest, CacheBustFingerprints.HASH_BYTES);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
