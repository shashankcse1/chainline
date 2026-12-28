package com.chainline.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.chainline.connector.StepResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class EmptyResultGuardTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final TemplateResolver templates = new TemplateResolver(mapper);

    @Test
    void failsHttp200WhenBodyArrayIsEmpty() throws Exception {
        ObjectNode step = mapper.createObjectNode();
        step.put("failOnEmpty", true);
        ObjectNode output = mapper.createObjectNode();
        output.put("status", 200);
        output.putArray("body");

        StepResult result = EmptyResultGuard.apply(step, StepResult.ok(output), templates);

        assertFalse(result.success());
        assertEquals("Empty result at body", result.error());
        assertEquals(200, result.output().path("status").asInt());
    }

    @Test
    void acceptsNonEmptyNestedArrayAndHonorsExplicitPath() throws Exception {
        ObjectNode step = mapper.readValue("""
                { "failOnEmpty": { "path": "body.items" } }
                """, ObjectNode.class);
        ObjectNode output = mapper.createObjectNode();
        output.put("status", 200);
        output.putObject("body").putArray("items").addObject().put("id", "1001");

        StepResult result = EmptyResultGuard.apply(step, StepResult.ok(output), templates);

        assertTrue(result.success());
    }

    @Test
    void leavesEmptyArraysSuccessfulWhenFailOnEmptyIsOff() {
        ObjectNode step = mapper.createObjectNode();
        ObjectNode output = mapper.createObjectNode();
        output.putArray("body");

        StepResult result = EmptyResultGuard.apply(step, StepResult.ok(output), templates);

        assertTrue(result.success());
    }
}
