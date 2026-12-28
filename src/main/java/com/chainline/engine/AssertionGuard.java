package com.chainline.engine;

import com.chainline.connector.StepResult;
import com.fasterxml.jackson.databind.JsonNode;

public final class AssertionGuard {
    private AssertionGuard() {}

    public static StepResult apply(JsonNode step, StepResult result, TemplateResolver templates) {
        if (result == null || !result.success()) {
            return result;
        }
        JsonNode rules = step == null ? null : step.get("assert");
        if (rules == null || rules.isNull() || rules.isMissingNode()) {
            return result;
        }
        JsonNode output = result.output();
        if (rules.isObject()) {
            return check(rules, output, templates);
        }
        if (!rules.isArray()) {
            return StepResult.fail("assert must be an object or array", output);
        }
        for (JsonNode rule : rules) {
            StepResult checked = check(rule, output, templates);
            if (!checked.success()) {
                return checked;
            }
        }
        return result;
    }

    private static StepResult check(JsonNode rule, JsonNode output, TemplateResolver templates) {
        if (rule == null || !rule.isObject()) {
            return StepResult.fail("assert rule must be an object", output);
        }
        String path = rule.path("path").asText("");
        JsonNode value = path.isBlank() ? output : templates.lookup(path, output);
        if (rule.path("exists").asBoolean(false) && missing(value)) {
            return StepResult.fail("Assertion failed: " + display(path) + " is missing", output);
        }
        if (rule.has("equals") && !text(value).equals(text(rule.get("equals")))) {
            return StepResult.fail("Assertion failed: " + display(path) + " equals " + text(value), output);
        }
        if (rule.has("notEquals") && text(value).equals(text(rule.get("notEquals")))) {
            return StepResult.fail("Assertion failed: " + display(path) + " was " + text(value), output);
        }
        if (rule.has("minCount")) {
            int min = rule.path("minCount").asInt();
            int count = count(value);
            if (count < min) {
                return StepResult.fail("Assertion failed: " + display(path) + " count " + count, output);
            }
        }
        if (rule.has("equalsCount")) {
            int expected = rule.path("equalsCount").asInt();
            int count = count(value);
            if (count != expected) {
                return StepResult.fail("Assertion failed: " + display(path) + " count " + count, output);
            }
        }
        if (rule.path("truthy").asBoolean(false) && (missing(value) || text(value).isBlank() || "false".equalsIgnoreCase(text(value)))) {
            return StepResult.fail("Assertion failed: " + display(path) + " is not truthy", output);
        }
        return StepResult.ok(output);
    }

    private static int count(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return 0;
        }
        if (value.isArray() || value.isObject()) {
            return value.size();
        }
        if (value.isNumber()) {
            return value.asInt();
        }
        return value.asText("").isBlank() ? 0 : 1;
    }

    private static boolean missing(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode();
    }

    private static String text(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? "" : value.asText();
    }

    private static String display(String path) {
        return path == null || path.isBlank() ? "output" : path;
    }
}
