package com.chainline.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

public record WorkflowResponse(int httpStatus, JsonNode body) {
    public static WorkflowResponse runView(ObjectNode runView) {
        return new WorkflowResponse(200, runView);
    }

    public static WorkflowResponse from(JsonNode definition, ObjectNode runView, TemplateResolver templates) {
        JsonNode response = definition == null ? null : definition.get("response");
        if (response == null || response.isNull() || response.isMissingNode()) {
            return runView(runView);
        }
        if (response.isValueNode()) {
            return new WorkflowResponse(200, response);
        }
        ObjectNode context = responseContext(runView);
        int status = response.path("httpStatus").asInt(response.path("status").asInt(200));
        JsonNode body = selectBody(response, runView.path("status").asText(""), context, templates);
        if (body == null || body.isMissingNode()) {
            return new WorkflowResponse(status, runView);
        }
        JsonNode resolved = templates.resolve(body, context);
        return new WorkflowResponse(status, resolved == null ? TextNode.valueOf("") : resolved);
    }

    private static ObjectNode responseContext(ObjectNode runView) {
        ObjectNode context = JsonNodeFactory.instance.objectNode();
        context.set("input", runView.path("input"));
        context.set("steps", runView.path("context").path("steps"));
        ObjectNode run = context.putObject("run");
        run.put("id", runView.path("id").asText());
        run.put("status", runView.path("status").asText());
        run.put("error", runView.path("error").asText(null));
        run.put("workflowId", runView.path("workflowId").asText());
        return context;
    }

    private static JsonNode selectBody(JsonNode response, String runStatus, ObjectNode context, TemplateResolver templates) {
        if (response.has("if") || response.has("then") || response.has("else")) {
            JsonNode when = response.has("if") ? response.get("if") : response.get("when");
            return conditionPasses(when, context, templates) ? response.get("then") : response.get("else");
        }
        if (response.has("switch") || response.has("cases")) {
            JsonNode on = resolveSwitchValue(response.has("switch") ? response.get("switch") : response.get("on"), context, templates);
            JsonNode cases = response.path("cases");
            if (cases.isArray()) {
                for (JsonNode candidate : cases) {
                    if (switchMatches(candidate, on, context, templates)) {
                        return candidate.has("body") ? candidate.get("body") : candidate.get("then");
                    }
                }
            }
            return response.get("default");
        }
        if (response.has("body")) {
            return response.get("body");
        }
        return switch (runStatus) {
            case "succeeded" -> firstPresent(response, "success", "succeeded");
            case "failed" -> firstPresent(response, "failure", "failed");
            case "paused" -> firstPresent(response, "paused", "failure", "failed");
            case "running" -> firstPresent(response, "running");
            default -> firstPresent(response, runStatus);
        };
    }

    private static JsonNode resolveSwitchValue(JsonNode on, ObjectNode context, TemplateResolver templates) {
        if (on == null || on.isNull() || on.isMissingNode()) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (on.isTextual() && !on.asText().contains("{{")) {
            return templates.lookup(on.asText().trim(), context);
        }
        return templates.resolve(on, context);
    }

    private static boolean switchMatches(JsonNode candidate, JsonNode on, ObjectNode context, TemplateResolver templates) {
        if (candidate == null || !candidate.isObject()) {
            return false;
        }
        if (candidate.has("when") && !conditionPasses(candidate.get("when"), context, templates)) {
            return false;
        }
        String actual = on == null || on.isNull() ? "" : on.asText();
        if (candidate.has("equals")) {
            return actual.equals(candidate.path("equals").asText());
        }
        if (candidate.has("in") && candidate.get("in").isArray()) {
            for (JsonNode option : candidate.get("in")) {
                if (actual.equals(option.asText())) {
                    return true;
                }
            }
            return false;
        }
        return candidate.has("when");
    }

    private static boolean conditionPasses(JsonNode when, ObjectNode context, TemplateResolver templates) {
        if (when == null || when.isMissingNode() || when.isNull()) {
            return true;
        }
        if (when.isBoolean()) {
            return when.asBoolean();
        }
        JsonNode resolved = templates.resolve(when, context);
        if (resolved.has("path")) {
            JsonNode value = templates.lookup(resolved.path("path").asText().replace("{{", "").replace("}}", "").trim(), context);
            if (resolved.has("equals")) {
                return value.asText("").equals(resolved.path("equals").asText());
            }
            if (resolved.has("notEquals")) {
                return !value.asText("").equals(resolved.path("notEquals").asText());
            }
            if (resolved.path("truthy").asBoolean(false)) {
                return !value.isNull() && !value.asText("").isBlank() && !"false".equalsIgnoreCase(value.asText());
            }
            if (resolved.path("exists").asBoolean(false)) {
                return value != null && !value.isNull() && !value.isMissingNode();
            }
        }
        return resolved.asBoolean(false) || (!resolved.isNull() && !resolved.asText("").isBlank());
    }

    private static JsonNode firstPresent(JsonNode response, String... keys) {
        for (String key : keys) {
            if (response.has(key)) {
                return response.get(key);
            }
        }
        return null;
    }
}
