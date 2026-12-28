package com.chainline.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class InputValidator {
    private InputValidator() {}

    public static String validate(JsonNode schema, JsonNode input) {
        if (schema == null || schema.isMissingNode() || schema.isNull()) {
            return null;
        }
        JsonNode payload = input == null || input.isNull() || input.isMissingNode() ? null : input;
        List<String> errors = new ArrayList<>();
        JsonNode required = schema.path("required");
        if (required.isArray()) {
            for (JsonNode field : required) {
                String name = field.asText();
                if (payload == null || !payload.has(name) || payload.get(name).isNull()) {
                    errors.add(name + " is required");
                }
            }
        }
        JsonNode properties = schema.path("properties");
        if (properties.isObject() && payload != null && payload.isObject()) {
            properties.fields().forEachRemaining(entry -> {
                if (!payload.has(entry.getKey()) || payload.get(entry.getKey()).isNull()) {
                    return;
                }
                String expected = entry.getValue().path("type").asText("").toLowerCase(Locale.ROOT);
                if (!expected.isBlank() && !matches(expected, payload.get(entry.getKey()))) {
                    errors.add(entry.getKey() + " must be " + expected);
                }
            });
        }
        return errors.isEmpty() ? null : String.join("; ", errors);
    }

    private static boolean matches(String type, JsonNode value) {
        return switch (type) {
            case "string" -> value.isTextual();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber();
            case "boolean" -> value.isBoolean();
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            default -> true;
        };
    }
}
