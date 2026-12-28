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
        int status = response.path("httpStatus").asInt(response.path("status").asInt(200));
        JsonNode body = selectBody(response, runView.path("status").asText(""));
        if (body == null || body.isMissingNode()) {
            return new WorkflowResponse(status, runView);
        }
        ObjectNode context = JsonNodeFactory.instance.objectNode();
        context.set("input", runView.path("input"));
        context.set("steps", runView.path("context").path("steps"));
        ObjectNode run = context.putObject("run");
        run.put("id", runView.path("id").asText());
        run.put("status", runView.path("status").asText());
        run.put("error", runView.path("error").asText(null));
        run.put("workflowId", runView.path("workflowId").asText());
        JsonNode resolved = templates.resolve(body, context);
        return new WorkflowResponse(status, resolved == null ? TextNode.valueOf("") : resolved);
    }

    private static JsonNode selectBody(JsonNode response, String runStatus) {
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

    private static JsonNode firstPresent(JsonNode response, String... keys) {
        for (String key : keys) {
            if (response.has(key)) {
                return response.get(key);
            }
        }
        return null;
    }
}
