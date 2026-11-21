package com.miqroera.miqrokey.controlplane.config;

import io.swagger.v3.oas.models.media.Schema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * #1212: the wire and the contract disagreed about optional fields. Jackson
 * serializes with {@code Include.ALWAYS} (no {@code default-property-inclusion}
 * override anywhere), so a nullable record component always arrives — as
 * {@code "projectTag": null} — while springdoc emitted it as
 * {@code "type": "string"} outside {@code required}: a key a schema-validating
 * client must treat as absent-and-string, i.e. every normal response violated
 * the contract and {@code gen:types} produced {@code projectTag?: string} for a
 * key that is in fact always present.
 *
 * <p>
 * Contract follows implementation (issue option 1): every property springdoc
 * leaves outside {@code required} is declared nullable. This is exactly true
 * under {@code Include.ALWAYS} — a property is either {@code @NotNull}/
 * {@code @JsonProperty(required)} (in {@code required}, untouched) or accepts
 * and emits {@code null}. swagger-core 2.2.55 has no global switch for this
 * ({@code nullable} otherwise comes only from {@code @Schema(nullable=true)} /
 * {@code Nullable} annotations — verified by decompiling
 * {@code ModelResolver.resolveNullable}), so the post-pass runs on the finished
 * document: inline-typed properties gain the 3.1 {@code null} type
 * ({@code type: ["string", "null"]}), and a bare {@code $ref} — which must not
 * grow an unrelated inline type — is wrapped as
 * {@code anyOf: [$ref, {type: "null"}]}.
 * </p>
 *
 * <p>
 * Widening a type to accept {@code null} is a loosening per
 * {@code deploy/openapi/check-openapi-breaking.py} (type sets are compared as
 * sets; nullable-dropped is the only breaking direction), so refreshing the
 * baseline with this customizer is not a breaking change.
 * </p>
 */
@Configuration
public class OpenApiOptionalNullable {

    /**
     * The 3.1 null type: {@code type: "null"} is the JSON Schema way to say null.
     */
    private static final String NULL_TYPE = "null";

    @Bean
    OpenApiCustomizer optionalPropertiesAreNullable() {
        return openApi -> {
            Map<String, Schema> schemas = openApi.getComponents() != null ? openApi.getComponents().getSchemas() : null;
            if (schemas == null) {
                return;
            }
            for (Schema schema : schemas.values()) {
                markNullable(schema);
            }
        };
    }

    /**
     * Makes every property that is not {@code required} nullable, in place.
     * Components referenced by {@code $ref} are processed through their own entry
     * in the component map, so recursion here only has to cover nested objects and
     * array items one level down (a schema nested inside a component cannot itself
     * be a component).
     */
    private void markNullable(Schema schema) {
        if (schema == null) {
            return;
        }
        Map<String, Schema> properties = schema.getProperties();
        if (properties == null || properties.isEmpty()) {
            return;
        }
        List<String> required = schema.getRequired();
        for (Map.Entry<String, Schema> entry : properties.entrySet()) {
            if (required != null && required.contains(entry.getKey())) {
                continue;
            }
            Schema property = entry.getValue();
            if (property == null || alreadyNullable(property)) {
                continue;
            }
            if (property.get$ref() != null && property.getAnyOf() == null) {
                Schema nullType = new Schema();
                nullType.addType(NULL_TYPE);
                Schema wrapper = new Schema();
                wrapper.addAnyOfItem(property);
                wrapper.addAnyOfItem(nullType);
                entry.setValue(wrapper);
                continue;
            }
            property.addType(NULL_TYPE);
            property.setNullable(Boolean.TRUE);
        }
    }

    /** True when the property already accepts null (idempotence on re-runs). */
    private boolean alreadyNullable(Schema property) {
        if (Boolean.TRUE.equals(property.getNullable())) {
            return true;
        }
        if (property.getTypes() != null && property.getTypes().contains(NULL_TYPE)) {
            return true;
        }
        return property.getAnyOf() != null || property.getOneOf() != null;
    }
}
