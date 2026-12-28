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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChainEngineTest {
    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    ObjectMapper mapper;

    @Test
    void chainsRestAndScriptAndResumesFailedStep() throws Exception {
        String connection = """
                {
                  "id": "it-mock",
                  "name": "IT mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port);
        post("/api/connections", connection);

        String script = """
                {
                  "id": "it-script",
                  "name": "echo order",
                  "runtime": "bash",
                  "source": "python3 -c 'import json,sys; data=json.load(sys.stdin); print(json.dumps({\\"orderId\\": data[\\"args\\"][\\"order\\"][\\"id\\"]}))'"
                }
                """;
        post("/api/scripts", script);

        String workflow = """
                {
                  "id": "it-chain",
                  "name": "IT chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "fetchOrder",
                        "type": "rest",
                        "connectionId": "it-mock",
                        "method": "GET",
                        "path": "/mock/orders/{{input.orderId}}"
                      },
                      {
                        "id": "build",
                        "type": "script",
                        "connectionId": "it-shell",
                        "scriptId": "it-script",
                        "args": { "order": "{{steps.fetchOrder.body}}" }
                      },
                      {
                        "id": "gate",
                        "type": "rest",
                        "connectionId": "it-mock",
                        "method": "GET",
                        "path": "/mock/gate"
                      }
                    ]
                  }
                }
                """;
        post("/api/connections", """
                { "id": "it-shell", "name": "shell", "kind": "script", "config": { "runtime": "bash" } }
                """);
        post("/api/workflows", workflow);
        post("/mock/gate/close", "{}");

        JsonNode failed = post("/api/workflows/it-chain/runs", "{ \"input\": { \"orderId\": \"1001\" } }");
        assertEquals("failed", failed.path("status").asText());
        assertEquals("gate", failed.path("failedStepId").asText());
        assertEquals("succeeded", failed.path("steps").get(0).path("status").asText());
        assertEquals("1001", failed.path("context").path("steps").path("build").path("output").path("orderId").asText());

        post("/mock/gate/open", "{}");
        JsonNode resumed = post("/api/runs/" + failed.path("id").asText() + "/resume", "{}");
        assertEquals("succeeded", resumed.path("status").asText());
        assertEquals("open", resumed.path("context").path("steps").path("gate").path("body").path("status").asText());
        assertTrue(resumed.path("steps").size() >= 3);
    }

    private JsonNode post(String path, String body) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = rest.postForEntity(path, new HttpEntity<>(body, headers), String.class);
        return mapper.readTree(response.getBody() == null ? "{}" : response.getBody());
    }
}
