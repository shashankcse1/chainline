package com.chainline.connector;

import com.fasterxml.jackson.databind.JsonNode;

public record StepResult(boolean success, JsonNode output, String error) {
    public static StepResult ok(JsonNode output) {
        return new StepResult(true, output, null);
    }

    public static StepResult fail(String error, JsonNode output) {
        return new StepResult(false, output, error);
    }
}
