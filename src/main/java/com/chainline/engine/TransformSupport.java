package com.chainline.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
public final class TransformSupport {
    private TransformSupport() {}

    public static JsonNode apply(JsonNode value, JsonNode step, ObjectMapper mapper) {
        if (value == null || !value.isObject()) {
            return value;
        }
        ObjectNode result = ((ObjectNode) value).deepCopy();
        JsonNode rename = step.get("rename");
        if (rename != null && rename.isObject()) {
            rename.fields().forEachRemaining(entry -> {
                if (result.has(entry.getKey())) {
                    result.set(entry.getValue().asText(), result.get(entry.getKey()));
                    result.remove(entry.getKey());
                }
            });
        }
        JsonNode defaults = step.get("defaults");
        if (defaults != null && defaults.isObject()) {
            defaults.fields().forEachRemaining(entry -> {
                if (!result.has(entry.getKey()) || result.get(entry.getKey()).isNull()) {
                    result.set(entry.getKey(), entry.getValue());
                }
            });
        }
        JsonNode omit = step.get("omit");
        if (omit != null && omit.isArray()) {
            omit.forEach(item -> result.remove(item.asText()));
        }
        JsonNode pick = step.get("pick");
        if (pick != null && pick.isArray()) {
            ObjectNode picked = mapper.createObjectNode();
            for (JsonNode item : pick) {
                String field = item.asText();
                if (result.has(field)) {
                    picked.set(field, result.get(field));
                }
            }
            return picked;
        }
        return result;
    }

    public static boolean hasRules(JsonNode step) {
        return step.has("pick") || step.has("omit") || step.has("rename") || step.has("defaults");
    }
}
