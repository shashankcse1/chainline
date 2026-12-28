package com.chainline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentFriendlyTest {
    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    ObjectMapper mapper;

    @Test
    void schemaValidationDryRunAndRunFilters() throws Exception {
        JsonNode schema = get("/api/schema");
        assertEquals("chainline", schema.path("service").asText());
        assertTrue(schema.path("stepTypes").isArray());
        assertTrue(schema.path("agentLoop").isArray());
        assertTrue(schema.path("connectionKinds").isArray());

        post("/api/connections", """
                {
                  "id": "agent-mock",
                  "name": "Agent mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));

        ResponseEntity<String> invalidSave = postEntity("/api/workflows", """
                {
                  "id": "agent-bad",
                  "definition": {
                    "steps": [
                      { "id": "fetch", "type": "rest", "path": "/mock/orders/1" }
                    ]
                  }
                }
                """);
        assertEquals(HttpStatus.BAD_REQUEST, invalidSave.getStatusCode());
        JsonNode invalidBody = mapper.readTree(invalidSave.getBody());
        assertEquals("WORKFLOW_INVALID", invalidBody.path("code").asText());
        assertFalse(invalidBody.path("retryable").asBoolean(true));
        assertEquals("fetch", invalidBody.path("details").path("errors").get(0).path("stepId").asText());
        assertEquals("connectionId", invalidBody.path("details").path("errors").get(0).path("field").asText());

        JsonNode scheduled = post("/api/workflows/validate", """
                {
                  "definition": {
                    "trigger": { "schedule": { "everyMs": 60000 } },
                    "steps": [
                      {
                        "id": "fetch",
                        "type": "rest",
                        "connectionId": "agent-mock",
                        "path": "/mock/orders/1"
                      }
                    ]
                  }
                }
                """);
        assertFalse(scheduled.path("valid").asBoolean(true));
        assertEquals("trigger.schedule", scheduled.path("errors").get(0).path("field").asText());
        assertTrue(scheduled.path("errors").get(0).path("message").asText().contains("trigger.schedule"));

        JsonNode checked = post("/api/workflows/validate", """
                {
                  "definition": {
                    "steps": [
                      {
                        "id": "fetch",
                        "type": "rest",
                        "connectionId": "missing-connection",
                        "path": "/mock/orders/{{input.orderId}}"
                      }
                    ]
                  }
                }
                """);
        assertFalse(checked.path("valid").asBoolean(true));
        assertEquals("connectionId", checked.path("errors").get(0).path("field").asText());

        post("/api/workflows", """
                {
                  "id": "agent-chain",
                  "name": "Agent chain",
                  "definition": {
                    "input": { "required": ["orderId"], "properties": { "orderId": { "type": "string" } } },
                    "steps": [
                      {
                        "id": "fetchOrder",
                        "type": "rest",
                        "connectionId": "agent-mock",
                        "method": "GET",
                        "path": "/mock/orders/{{input.orderId}}"
                      },
                      {
                        "id": "fetchCustomer",
                        "type": "rest",
                        "connectionId": "agent-mock",
                        "method": "GET",
                        "path": "/mock/customers/{{steps.fetchOrder.body.customerId}}"
                      }
                    ]
                  }
                }
                """);

        JsonNode savedCheck = post("/api/workflows/agent-chain/validate", "{}");
        assertTrue(savedCheck.path("valid").asBoolean(false));

        JsonNode before = get("/api/runs?workflowId=agent-chain");
        assertEquals(0, before.size());

        JsonNode plan = post("/api/workflows/agent-chain/dry-run", """
                { "input": { "orderId": "1001" } }
                """);
        assertTrue(plan.path("dryRun").asBoolean(false));
        assertEquals("/mock/orders/1001", plan.path("steps").get(0).path("request").path("path").asText());
        assertEquals(
                "/mock/customers/{{steps.fetchOrder.body.customerId}}",
                plan.path("steps").get(1).path("request").path("path").asText());

        JsonNode afterDryRun = get("/api/runs?workflowId=agent-chain");
        assertEquals(0, afterDryRun.size());

        JsonNode started = post("/api/workflows/agent-chain/runs", """
                { "action": "start", "idempotencyKey": "agent-1001", "input": { "orderId": "1001" } }
                """);
        assertEquals("succeeded", started.path("status").asText());

        JsonNode filtered = get("/api/runs?workflowId=agent-chain&status=succeeded");
        assertEquals(1, filtered.size());
        assertEquals(started.path("id").asText(), filtered.get(0).path("id").asText());

        JsonNode otherStatus = get("/api/runs?workflowId=agent-chain&status=failed");
        assertEquals(0, otherStatus.size());

        ResponseEntity<String> missing = rest.getForEntity("/api/workflows/does-not-exist", String.class);
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
        JsonNode missingBody = mapper.readTree(missing.getBody());
        assertEquals("NOT_FOUND", missingBody.path("code").asText());
        assertTrue(missingBody.path("error").asText().contains("Workflow not found"));
    }

    private JsonNode get(String path) throws Exception {
        ResponseEntity<String> response = rest.getForEntity(path, String.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(), response.getBody());
        return mapper.readTree(response.getBody());
    }

    private JsonNode post(String path, String body) throws Exception {
        ResponseEntity<String> response = postEntity(path, body);
        assertTrue(response.getStatusCode().is2xxSuccessful(), response.getBody());
        return mapper.readTree(response.getBody());
    }

    private ResponseEntity<String> postEntity(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }
}
