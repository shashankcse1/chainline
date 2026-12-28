package com.chainline.engine;

import com.chainline.connector.StepResult;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

public final class EmptyResultGuard {
    private EmptyResultGuard() {}

    public static StepResult apply(JsonNode step, StepResult result, TemplateResolver templates) {
        if (result == null || !result.success()) {
            return result;
        }
        JsonNode rule = step == null ? null : step.get("failOnEmpty");
        if (rule == null || rule.isNull() || rule.isMissingNode() || (rule.isBoolean() && !rule.asBoolean())) {
            return result;
        }

        JsonNode output = result.output();
        int minCount = minCount(rule);
        List<String> paths = paths(rule, output);
        if (paths.isEmpty()) {
            return StepResult.fail("failOnEmpty could not find an array in the step output", output);
        }
        for (String path : paths) {
            JsonNode value = valueAt(path, output, templates);
            if (value == null || value.isNull() || value.isMissingNode()) {
                return StepResult.fail("Empty result at " + display(path), output);
            }
            if (!value.isArray()) {
                return StepResult.fail("failOnEmpty path " + display(path) + " is not an array", output);
            }
            if (value.size() < minCount) {
                return StepResult.fail("Empty result at " + display(path), output);
            }
        }
        return result;
    }

    private static int minCount(JsonNode rule) {
        if (rule.isObject() && rule.has("minCount")) {
            return Math.max(1, rule.path("minCount").asInt(1));
        }
        return 1;
    }

    private static List<String> paths(JsonNode rule, JsonNode output) {
        List<String> paths = new ArrayList<>();
        if (rule.isTextual()) {
            paths.add(rule.asText().trim());
            return paths;
        }
        if (rule.isArray()) {
            rule.forEach(item -> {
                if (item != null && item.isTextual() && !item.asText().isBlank()) {
                    paths.add(item.asText().trim());
                }
            });
            return paths;
        }
        if (rule.isObject()) {
            if (rule.path("path").isTextual() && !rule.path("path").asText().isBlank()) {
                paths.add(rule.path("path").asText().trim());
            }
            JsonNode listed = rule.get("paths");
            if (listed != null && listed.isArray()) {
                listed.forEach(item -> {
                    if (item != null && item.isTextual() && !item.asText().isBlank()) {
                        paths.add(item.asText().trim());
                    }
                });
            }
            if (!paths.isEmpty()) {
                return paths;
            }
        }
        String detected = detect(output);
        if (detected != null) {
            paths.add(detected);
        }
        return paths;
    }

    private static String detect(JsonNode output) {
        if (output == null || output.isNull() || output.isMissingNode()) {
            return null;
        }
        if (output.isArray()) {
            return "";
        }
        if (isArray(output.path("body"))) {
            return "body";
        }
        if (isArray(output.path("body").path("value"))) {
            return "body.value";
        }
        if (isArray(output.path("body").path("items"))) {
            return "body.items";
        }
        if (isArray(output.path("body").path("data"))) {
            return "body.data";
        }
        if (isArray(output.path("rows"))) {
            return "rows";
        }
        if (isArray(output.path("entries"))) {
            return "entries";
        }
        if (isArray(output.path("output"))) {
            return "output";
        }
        return null;
    }

    private static boolean isArray(JsonNode node) {
        return node != null && node.isArray();
    }

    private static JsonNode valueAt(String path, JsonNode output, TemplateResolver templates) {
        if (path == null || path.isBlank()) {
            return output;
        }
        return templates.lookup(path, output);
    }

    private static String display(String path) {
        return path == null || path.isBlank() ? "output" : path;
    }
}
