package com.chainline;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
class FailureDashboardTest {
    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    ObjectMapper mapper;

    @Test
    void dailyFailuresGroupByReasonAndStep() throws Exception {
        post("/api/connections", """
                {
                  "id": "dash-mock",
                  "name": "Dashboard mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "dash-fail",
                  "name": "Dashboard failure",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "callErp",
                        "type": "rest",
                        "connectionId": "dash-mock",
                        "method": "GET",
                        "path": "/mock/erp"
                      }
                    ]
                  }
                }
                """);

        JsonNode failed = post("/api/workflows/dash-fail/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("failed", failed.path("status").asText());
        assertEquals("callErp", failed.path("failedStepId").asText());

        JsonNode dashboard = get("/api/dashboard/daily-failures?days=7&zone=UTC");
        assertEquals("UTC", dashboard.path("zone").asText());
        assertEquals(7, dashboard.path("daily").size());
        assertTrue(dashboard.path("failures").asInt() >= 1);

        JsonNode match = null;
        for (JsonNode reason : dashboard.path("reasons")) {
            if ("dash-fail".equals(reason.path("workflowId").asText())
                    && "callErp".equals(reason.path("failedStepId").asText())) {
                match = reason;
                break;
            }
        }
        assertTrue(match != null, dashboard.toString());
        assertEquals("HTTP 503", match.path("reason").asText());
        assertTrue(match.path("count").asInt() >= 1);
        assertEquals(failed.path("id").asText(), match.path("runIds").get(0).asText());

        ResponseEntity<String> badDays = rest.getForEntity("/api/dashboard/daily-failures?days=0", String.class);
        assertEquals(HttpStatus.BAD_REQUEST, badDays.getStatusCode());

        ResponseEntity<String> badZone = rest.getForEntity("/api/dashboard/daily-failures?zone=Not/AZone", String.class);
        assertEquals(HttpStatus.BAD_REQUEST, badZone.getStatusCode());
    }

    private JsonNode get(String path) throws Exception {
        ResponseEntity<String> response = rest.getForEntity(path, String.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(), response.getBody());
        return mapper.readTree(response.getBody());
    }

    private JsonNode post(String path, String body) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = rest.postForEntity(path, new HttpEntity<>(body, headers), String.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(), response.getBody());
        return mapper.readTree(response.getBody());
    }
}
