package com.chainline.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.chainline.connector.StepResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class AssertionGuardTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final TemplateResolver templates = new TemplateResolver(mapper);

    @Test
    void failsWhenStatusOrCountDoesNotMatch() {
        ObjectNode step = mapper.createObjectNode();
        var rules = step.putArray("assert");
        rules.addObject().put("path", "body.status").put("equals", "ready");
        rules.addObject().put("path", "body.items").put("equalsCount", 1);

        ObjectNode output = mapper.createObjectNode();
        ObjectNode body = output.putObject("body");
        body.put("status", "ready");
        body.putArray("items").addObject().put("id", "1");
        assertTrue(AssertionGuard.apply(step, StepResult.ok(output), templates).success());

        body.put("status", "pending");
        StepResult failed = AssertionGuard.apply(step, StepResult.ok(output), templates);
        assertFalse(failed.success());
        assertEquals("Assertion failed: body.status equals pending", failed.error());
    }
}
