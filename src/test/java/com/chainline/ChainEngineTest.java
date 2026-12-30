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
        JsonNode resumed = post("/api/runs/" + failed.path("id").asText(), "{ \"action\": \"resume\" }");
        assertEquals("succeeded", resumed.path("status").asText());
        assertEquals("open", resumed.path("context").path("steps").path("gate").path("body").path("status").asText());
        assertTrue(resumed.path("steps").size() >= 3);
    }

    @Test
    void retriggersASucceededRunAsANewRun() throws Exception {
        post("/api/connections", """
                {
                  "id": "retrigger-mock",
                  "name": "Retrigger mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "retrigger-chain",
                  "name": "Retrigger chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "fetchOrder",
                        "type": "rest",
                        "connectionId": "retrigger-mock",
                        "method": "GET",
                        "path": "/mock/orders/{{input.orderId}}"
                      }
                    ]
                  }
                }
                """);

        JsonNode first = post("/api/workflows/retrigger-chain/runs", """
                { "action": "start", "idempotencyKey": "retrigger-1001", "input": { "orderId": "1001" } }
                """);
        assertEquals("succeeded", first.path("status").asText(), first.toString());
        String firstId = first.path("id").asText();

        JsonNode again = post("/api/runs/" + firstId, "{ \"action\": \"retrigger\" }");
        assertEquals("succeeded", again.path("status").asText(), again.toString());
        assertTrue(!firstId.equals(again.path("id").asText()), again.toString());
        assertEquals("1001", again.path("input").path("orderId").asText());
        assertEquals("1001", again.path("context").path("steps").path("fetchOrder").path("body").path("id").asText());

        JsonNode original = mapper.readTree(rest.getForObject("/api/runs/" + firstId, String.class));
        assertEquals("succeeded", original.path("status").asText());

        ResponseEntity<String> resume = postEntity("/api/runs/" + firstId, "{ \"action\": \"resume\" }");
        assertEquals(HttpStatus.CONFLICT, resume.getStatusCode());
        assertTrue(resume.getBody() != null && resume.getBody().contains("Only failed or paused runs can be resumed"));

        ResponseEntity<String> sameKey = postEntity("/api/runs/" + firstId, """
                { "action": "retrigger", "idempotencyKey": "retrigger-1001" }
                """);
        assertEquals(HttpStatus.CONFLICT, sameKey.getStatusCode());

        post("/mock/gate/close", "{}");
        post("/api/workflows", """
                {
                  "id": "retrigger-failed",
                  "name": "Retrigger failed",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "gate",
                        "type": "rest",
                        "connectionId": "retrigger-mock",
                        "method": "GET",
                        "path": "/mock/gate"
                      }
                    ]
                  }
                }
                """);
        JsonNode failed = post("/api/workflows/retrigger-failed/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("failed", failed.path("status").asText(), failed.toString());
        ResponseEntity<String> failedRetrigger = postEntity(
                "/api/runs/" + failed.path("id").asText(), "{ \"action\": \"retrigger\" }");
        assertEquals(HttpStatus.CONFLICT, failedRetrigger.getStatusCode());
        post("/mock/gate/open", "{}");
    }

    @Test
    void pausesAndResumesFromRequestBody() throws Exception {
        post("/api/connections", """
                {
                  "id": "pause-mock",
                  "name": "Pause mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "pause-chain",
                  "name": "Pause chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "slow",
                        "type": "rest",
                        "connectionId": "pause-mock",
                        "method": "GET",
                        "path": "/mock/slow"
                      },
                      {
                        "id": "fetchOrder",
                        "type": "rest",
                        "connectionId": "pause-mock",
                        "method": "GET",
                        "path": "/mock/orders/{{input.orderId}}"
                      }
                    ]
                  }
                }
                """);

        JsonNode started = post("/api/workflows/pause-chain/runs", """
                { "action": "start", "async": true, "input": { "orderId": "1001" } }
                """);
        assertEquals("running", started.path("status").asText());

        JsonNode pauseAck = post("/api/runs/" + started.path("id").asText(), "{ \"action\": \"pause\" }");
        assertTrue(pauseAck.path("pauseRequested").asBoolean() || "paused".equals(pauseAck.path("status").asText()));

        JsonNode paused = waitForStatus(started.path("id").asText(), "paused");
        assertEquals("fetchOrder", paused.path("currentStepId").asText());
        assertEquals("succeeded", paused.path("steps").get(0).path("status").asText());

        JsonNode resumed = post("/api/runs", """
                { "action": "resume", "runId": "%s" }
                """.formatted(started.path("id").asText()));
        assertEquals("succeeded", resumed.path("status").asText());
        assertEquals("1001", resumed.path("context").path("steps").path("fetchOrder").path("body").path("id").asText());
    }

    @Test
    void treatsHttp200EmptyArrayAsFailureWhenConfigured() throws Exception {
        post("/api/connections", """
                {
                  "id": "empty-mock",
                  "name": "Empty mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "empty-chain",
                  "name": "Empty chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "search",
                        "type": "rest",
                        "connectionId": "empty-mock",
                        "method": "GET",
                        "path": "/mock/search",
                        "query": { "q": "{{input.q}}" },
                        "failOnEmpty": true
                      }
                    ]
                  }
                }
                """);

        JsonNode empty = post("/api/workflows/empty-chain/runs", """
                { "action": "start", "input": { "q": "missing" } }
                """);
        assertEquals("failed", empty.path("status").asText());
        assertEquals("search", empty.path("failedStepId").asText());
        assertEquals("Empty result at body", empty.path("error").asText());
        assertEquals(200, empty.path("steps").get(0).path("output").path("status").asInt());
        assertTrue(empty.path("steps").get(0).path("output").path("body").isArray());
        assertEquals(0, empty.path("steps").get(0).path("output").path("body").size());

        JsonNode found = post("/api/workflows/empty-chain/runs", """
                { "action": "start", "input": { "q": "riley.chen" } }
                """);
        assertEquals("succeeded", found.path("status").asText());
        assertEquals("Riley Chen", found.path("context").path("steps").path("search").path("body").get(0).path("name").asText());
    }

    @Test
    void mapsAndIteratesArrayResponses() throws Exception {
        post("/api/connections", """
                {
                  "id": "array-mock",
                  "name": "Array mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "array-chain",
                  "name": "Array chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "search",
                        "type": "rest",
                        "connectionId": "array-mock",
                        "method": "GET",
                        "path": "/mock/search",
                        "query": { "q": "all" },
                        "failOnEmpty": true
                      },
                      {
                        "id": "firstId",
                        "type": "rest",
                        "connectionId": "array-mock",
                        "method": "GET",
                        "path": "/mock/orders/{{steps.search.body.0.id}}"
                      },
                      {
                        "id": "notifyEach",
                        "forEach": "{{steps.search.body}}",
                        "as": "person",
                        "steps": [
                          {
                            "id": "notify",
                            "type": "rest",
                            "connectionId": "array-mock",
                            "method": "POST",
                            "path": "/mock/shipments",
                            "body": {
                              "orderId": "{{person.id}}",
                              "customerEmail": "{{person.name}}"
                            }
                          }
                        ]
                      }
                    ]
                  }
                }
                """);

        JsonNode run = post("/api/workflows/array-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("succeeded", run.path("status").asText());
        assertEquals("riley.chen", run.path("context").path("steps").path("search").path("body").get(0).path("id").asText());
        assertEquals("riley.chen", run.path("context").path("steps").path("firstId").path("body").path("id").asText());
        assertEquals(2, run.path("context").path("steps").path("notifyEach").path("count").asInt());
        assertEquals(2, run.path("context").path("steps").path("notifyEach").path("completed").asInt());
        assertEquals("shp-riley.chen", run.path("context").path("steps").path("notifyEach").path("results").get(0).path("steps").path("notify").path("body").path("shipmentId").asText());
        assertEquals("shp-morgan.lee", run.path("context").path("steps").path("notifyEach").path("results").get(1).path("steps").path("notify").path("body").path("shipmentId").asText());
    }

    @Test
    void supportsBranchingSwitchParallelMapPaginatePollAndHooks() throws Exception {
        post("/api/connections", """
                {
                  "id": "flow-mock",
                  "name": "Flow mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "flow-child",
                  "name": "Flow child",
                  "definition": {
                    "trigger": { "webhook": { "auth": { "type": "none" } } },
                    "resilience": { "maxAttempts": 1 },
                    "steps": [
                      {
                        "id": "childNotify",
                        "type": "rest",
                        "connectionId": "flow-mock",
                        "method": "POST",
                        "path": "/mock/shipments",
                        "body": { "orderId": "{{input.personId}}" }
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "flow-chain",
                  "name": "Flow chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "search",
                        "type": "rest",
                        "connectionId": "flow-mock",
                        "method": "GET",
                        "path": "/mock/search",
                        "query": { "q": "{{input.q}}" }
                      },
                      {
                        "id": "upsert",
                        "type": "if",
                        "when": { "path": "steps.search.body.0.id", "truthy": true },
                        "then": [
                          {
                            "id": "updatePerson",
                            "type": "rest",
                            "connectionId": "flow-mock",
                            "method": "POST",
                            "path": "/mock/shipments",
                            "body": { "orderId": "update" }
                          }
                        ],
                        "else": [
                          {
                            "id": "createPerson",
                            "type": "rest",
                            "connectionId": "flow-mock",
                            "method": "POST",
                            "path": "/mock/shipments",
                            "body": { "orderId": "create" }
                          }
                        ]
                      },
                      {
                        "id": "route",
                        "type": "switch",
                        "on": "{{input.status}}",
                        "cases": [
                          {
                            "equals": "open",
                            "steps": [
                              {
                                "id": "openPath",
                                "type": "rest",
                                "connectionId": "flow-mock",
                                "method": "GET",
                                "path": "/mock/status",
                                "query": { "value": "open" }
                              }
                            ]
                          }
                        ],
                        "default": [
                          {
                            "id": "defaultPath",
                            "type": "rest",
                            "connectionId": "flow-mock",
                            "method": "GET",
                            "path": "/mock/status",
                            "query": { "value": "other" }
                          }
                        ]
                      },
                      {
                        "id": "lookups",
                        "type": "parallel",
                        "steps": [
                          {
                            "id": "fetchOrder",
                            "type": "rest",
                            "connectionId": "flow-mock",
                            "method": "GET",
                            "path": "/mock/orders/1001"
                          },
                          {
                            "id": "fetchCustomer",
                            "type": "rest",
                            "connectionId": "flow-mock",
                            "method": "GET",
                            "path": "/mock/customers/c-9"
                          }
                        ]
                      },
                      {
                        "id": "shape",
                        "type": "map",
                        "value": {
                          "orderId": "{{steps.lookups.fetchOrder.body.id}}",
                          "email": "{{steps.fetchCustomer.body.email}}"
                        },
                        "assert": { "path": "orderId", "equals": "1001" }
                      },
                      {
                        "id": "allRows",
                        "type": "paginate",
                        "connectionId": "flow-mock",
                        "method": "GET",
                        "path": "/mock/pages",
                        "query": { "cursor": "{{page.cursor}}" },
                        "items": "body.items",
                        "next": "body.next",
                        "maxPages": 5
                      },
                      {
                        "id": "waitJob",
                        "type": "poll",
                        "connectionId": "flow-mock",
                        "method": "GET",
                        "path": "/mock/jobs/job-1",
                        "until": { "path": "body.status", "equals": "complete" },
                        "intervalMs": 20,
                        "maxAttempts": 5
                      },
                      {
                        "id": "groups",
                        "forEach": "{{input.groups}}",
                        "as": "group",
                        "steps": [
                          {
                            "id": "people",
                            "forEach": "{{group.people}}",
                            "as": "person",
                            "steps": [
                              {
                                "id": "notify",
                                "type": "workflow",
                                "workflowId": "flow-child",
                                "input": { "personId": "{{person.id}}" }
                              }
                            ]
                          }
                        ]
                      }
                    ]
                  }
                }
                """);

        JsonNode run = post("/api/workflows/flow-chain/runs", """
                {
                  "action": "start",
                  "input": {
                    "q": "riley.chen",
                    "status": "open",
                    "groups": [ { "people": [ { "id": "p-1" }, { "id": "p-2" } ] } ]
                  }
                }
                """);
        assertEquals("succeeded", run.path("status").asText(), run.toString());
        assertEquals("then", run.path("context").path("steps").path("upsert").path("branch").asText());
        assertEquals("open", run.path("context").path("steps").path("route").path("on").asText());
        assertEquals("1001", run.path("context").path("steps").path("shape").path("orderId").asText());
        assertEquals(6, run.path("context").path("steps").path("allRows").path("count").asInt());
        assertEquals("complete", run.path("context").path("steps").path("waitJob").path("body").path("status").asText());
        assertEquals(3, run.path("context").path("steps").path("waitJob").path("attempts").asInt());
        assertEquals("shp-p-2", run.path("context").path("steps").path("groups").path("results").get(0)
                .path("steps").path("people").path("results").get(1)
                .path("steps").path("notify").path("steps").path("childNotify").path("body").path("shipmentId").asText());

        JsonNode missing = post("/api/workflows/flow-chain/runs", """
                { "action": "start", "input": { "q": "missing", "status": "other", "groups": [] } }
                """);
        assertEquals("succeeded", missing.path("status").asText(), missing.toString());
        assertEquals("else", missing.path("context").path("steps").path("upsert").path("branch").asText());
        assertEquals("other", missing.path("context").path("steps").path("defaultPath").path("body").path("status").asText());

        JsonNode hooked = post("/api/hooks/flow-child", "{ \"personId\": \"hook-1\" }");
        assertEquals("succeeded", hooked.path("status").asText());
        assertEquals("shp-hook-1", hooked.path("context").path("steps").path("childNotify").path("body").path("shipmentId").asText());
    }

    @Test
    void compensatesEarlierStepsAfterALaterFailure() throws Exception {
        post("/api/connections", """
                {
                  "id": "comp-mock",
                  "name": "Compensate mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "comp-chain",
                  "name": "Compensate chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "createShipment",
                        "type": "rest",
                        "connectionId": "comp-mock",
                        "method": "POST",
                        "path": "/mock/shipments",
                        "body": { "orderId": "{{input.orderId}}" },
                        "compensate": {
                          "id": "cancelShipment",
                          "type": "rest",
                          "connectionId": "comp-mock",
                          "method": "POST",
                          "path": "/mock/shipments/cancel",
                          "body": { "shipmentId": "{{steps.createShipment.body.shipmentId}}" }
                        }
                      },
                      {
                        "id": "postErp",
                        "type": "rest",
                        "connectionId": "comp-mock",
                        "method": "GET",
                        "path": "/mock/erp"
                      }
                    ]
                  }
                }
                """);

        JsonNode failed = post("/api/workflows/comp-chain/runs", "{ \"input\": { \"orderId\": \"1001\" } }");
        assertEquals("failed", failed.path("status").asText());
        assertEquals("postErp", failed.path("failedStepId").asText());
        boolean compensated = false;
        boolean cancelled = false;
        for (JsonNode step : failed.path("steps")) {
            if ("createShipment".equals(step.path("stepId").asText()) && "compensated".equals(step.path("status").asText())) {
                compensated = true;
            }
            if ("createShipment.compensate".equals(step.path("stepId").asText())
                    && step.path("output").path("body").path("cancelled").asBoolean()) {
                cancelled = true;
            }
        }
        assertTrue(compensated);
        assertTrue(cancelled);
    }

    @Test
    void returnsConfiguredHttp200SuccessFailureOrStaticBody() throws Exception {
        post("/api/connections", """
                {
                  "id": "response-mock",
                  "name": "Response mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "response-chain",
                  "name": "Response chain",
                  "definition": {
                    "trigger": { "webhook": { "auth": { "type": "none" } } },
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "response": {
                      "httpStatus": 200,
                      "success": "success",
                      "failure": "failure"
                    },
                    "steps": [
                      {
                        "id": "search",
                        "type": "rest",
                        "connectionId": "response-mock",
                        "method": "GET",
                        "path": "/mock/search",
                        "query": { "q": "{{input.q}}" },
                        "failOnEmpty": true
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "static-chain",
                  "name": "Static chain",
                  "definition": {
                    "response": { "httpStatus": 200, "body": "accepted" },
                    "steps": [
                      {
                        "id": "fetchOrder",
                        "type": "rest",
                        "connectionId": "response-mock",
                        "method": "GET",
                        "path": "/mock/orders/{{input.orderId}}"
                      }
                    ]
                  }
                }
                """);

        ResponseEntity<String> success = postEntity("/api/workflows/response-chain/runs", """
                { "action": "start", "input": { "q": "riley.chen" } }
                """);
        assertEquals(200, success.getStatusCode().value());
        assertEquals("success", mapper.readTree(success.getBody()).asText());

        ResponseEntity<String> failure = postEntity("/api/workflows/response-chain/runs", """
                { "action": "start", "input": { "q": "missing" } }
                """);
        assertEquals(200, failure.getStatusCode().value());
        assertEquals("failure", mapper.readTree(failure.getBody()).asText());

        ResponseEntity<String> hooked = postEntity("/api/hooks/response-chain", "{ \"q\": \"riley.chen\" }");
        assertEquals(200, hooked.getStatusCode().value());
        assertEquals("success", mapper.readTree(hooked.getBody()).asText());

        ResponseEntity<String> staticBody = postEntity("/api/workflows/static-chain/runs", """
                { "action": "start", "input": { "orderId": "1001" } }
                """);
        assertEquals(200, staticBody.getStatusCode().value());
        assertEquals("accepted", mapper.readTree(staticBody.getBody()).asText());
    }

    @Test
    void supportsIfElseAndSwitchStepsAndResponseBranches() throws Exception {
        post("/api/connections", """
                {
                  "id": "branch-mock",
                  "name": "Branch mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "if-else-chain",
                  "name": "If else chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "steps": [
                      {
                        "id": "search",
                        "type": "rest",
                        "connectionId": "branch-mock",
                        "method": "GET",
                        "path": "/mock/search",
                        "query": { "q": "{{input.q}}" }
                      },
                      {
                        "id": "upsert",
                        "if": { "path": "steps.search.body.0.id", "truthy": true },
                        "then": [
                          {
                            "id": "updatePerson",
                            "type": "rest",
                            "connectionId": "branch-mock",
                            "method": "POST",
                            "path": "/mock/shipments",
                            "body": { "orderId": "update" }
                          }
                        ],
                        "else": [
                          {
                            "id": "createPerson",
                            "type": "rest",
                            "connectionId": "branch-mock",
                            "method": "POST",
                            "path": "/mock/shipments",
                            "body": { "orderId": "create" }
                          }
                        ]
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "switch-chain",
                  "name": "Switch chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "response": {
                      "httpStatus": 200,
                      "switch": "{{input.status}}",
                      "cases": [
                        { "equals": "open", "body": "success" },
                        { "in": ["closed", "done"], "body": "closed" }
                      ],
                      "default": "failure"
                    },
                    "steps": [
                      {
                        "id": "route",
                        "switch": "{{input.status}}",
                        "cases": [
                          {
                            "equals": "open",
                            "steps": [
                              {
                                "id": "openPath",
                                "type": "rest",
                                "connectionId": "branch-mock",
                                "method": "GET",
                                "path": "/mock/status",
                                "query": { "value": "open" }
                              }
                            ]
                          }
                        ],
                        "default": [
                          {
                            "id": "defaultPath",
                            "type": "rest",
                            "connectionId": "branch-mock",
                            "method": "GET",
                            "path": "/mock/status",
                            "query": { "value": "other" }
                          }
                        ]
                      }
                    ]
                  }
                }
                """);

        JsonNode updated = post("/api/workflows/if-else-chain/runs", """
                { "action": "start", "input": { "q": "riley.chen" } }
                """);
        assertEquals("succeeded", updated.path("status").asText());
        assertEquals("then", updated.path("context").path("steps").path("upsert").path("branch").asText());
        assertEquals("shp-update", updated.path("context").path("steps").path("updatePerson").path("body").path("shipmentId").asText());

        JsonNode created = post("/api/workflows/if-else-chain/runs", """
                { "action": "start", "input": { "q": "missing" } }
                """);
        assertEquals("succeeded", created.path("status").asText());
        assertEquals("else", created.path("context").path("steps").path("upsert").path("branch").asText());
        assertEquals("shp-create", created.path("context").path("steps").path("createPerson").path("body").path("shipmentId").asText());

        ResponseEntity<String> open = postEntity("/api/workflows/switch-chain/runs", """
                { "action": "start", "input": { "status": "open" } }
                """);
        assertEquals(200, open.getStatusCode().value());
        assertEquals("success", mapper.readTree(open.getBody()).asText());

        ResponseEntity<String> closed = postEntity("/api/workflows/switch-chain/runs", """
                { "action": "start", "input": { "status": "closed" } }
                """);
        assertEquals(200, closed.getStatusCode().value());
        assertEquals("closed", mapper.readTree(closed.getBody()).asText());

        ResponseEntity<String> other = postEntity("/api/workflows/switch-chain/runs", """
                { "action": "start", "input": { "status": "other" } }
                """);
        assertEquals(200, other.getStatusCode().value());
        assertEquals("failure", mapper.readTree(other.getBody()).asText());

        post("/api/workflows", """
                {
                  "id": "response-if-chain",
                  "name": "Response if chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1, "backoffMs": 10 },
                    "response": {
                      "httpStatus": 200,
                      "if": { "path": "run.status", "equals": "succeeded" },
                      "then": "success",
                      "else": "failure"
                    },
                    "steps": [
                      {
                        "id": "search",
                        "type": "rest",
                        "connectionId": "branch-mock",
                        "method": "GET",
                        "path": "/mock/search",
                        "query": { "q": "{{input.q}}" },
                        "failOnEmpty": true
                      }
                    ]
                  }
                }
                """);
        ResponseEntity<String> responseThen = postEntity("/api/workflows/response-if-chain/runs", """
                { "action": "start", "input": { "q": "riley.chen" } }
                """);
        assertEquals(200, responseThen.getStatusCode().value());
        assertEquals("success", mapper.readTree(responseThen.getBody()).asText());
        ResponseEntity<String> responseElse = postEntity("/api/workflows/response-if-chain/runs", """
                { "action": "start", "input": { "q": "missing" } }
                """);
        assertEquals(200, responseElse.getStatusCode().value());
        assertEquals("failure", mapper.readTree(responseElse.getBody()).asText());
    }

    @Test
    void runsSerialAndParallelMultithreadedCases() throws Exception {
        post("/api/connections", """
                {
                  "id": "thread-mock",
                  "name": "Thread mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "serial-parallel-chain",
                  "name": "Serial and parallel",
                  "definition": {
                    "resilience": { "maxAttempts": 1 },
                    "steps": [
                      {
                        "id": "prepare",
                        "type": "serial",
                        "steps": [
                          {
                            "id": "fetchOrder",
                            "type": "rest",
                            "connectionId": "thread-mock",
                            "method": "GET",
                            "path": "/mock/orders/{{input.orderId}}"
                          },
                          {
                            "id": "fetchCustomer",
                            "type": "rest",
                            "connectionId": "thread-mock",
                            "method": "GET",
                            "path": "/mock/customers/{{steps.fetchOrder.body.customerId}}"
                          }
                        ]
                      },
                      {
                        "id": "slowPair",
                        "type": "parallel",
                        "maxConcurrency": 2,
                        "steps": [
                          {
                            "id": "slowA",
                            "type": "rest",
                            "connectionId": "thread-mock",
                            "method": "GET",
                            "path": "/mock/slow"
                          },
                          {
                            "id": "slowB",
                            "type": "rest",
                            "connectionId": "thread-mock",
                            "method": "GET",
                            "path": "/mock/slow"
                          }
                        ]
                      },
                      {
                        "id": "notifyEach",
                        "forEach": "{{input.people}}",
                        "as": "person",
                        "mode": "parallel",
                        "maxConcurrency": 2,
                        "steps": [
                          {
                            "id": "notify",
                            "type": "rest",
                            "connectionId": "thread-mock",
                            "method": "POST",
                            "path": "/mock/shipments",
                            "body": { "orderId": "{{person.id}}" }
                          }
                        ]
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "serial-slow-chain",
                  "name": "Serial slow",
                  "definition": {
                    "resilience": { "maxAttempts": 1 },
                    "steps": [
                      {
                        "id": "slowA",
                        "type": "rest",
                        "connectionId": "thread-mock",
                        "method": "GET",
                        "path": "/mock/slow"
                      },
                      {
                        "id": "slowB",
                        "type": "rest",
                        "connectionId": "thread-mock",
                        "method": "GET",
                        "path": "/mock/slow"
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "workflow-parallel-chain",
                  "name": "Workflow parallel",
                  "definition": {
                    "mode": "parallel",
                    "maxConcurrency": 2,
                    "resilience": { "maxAttempts": 1 },
                    "steps": [
                      {
                        "id": "slowA",
                        "type": "rest",
                        "connectionId": "thread-mock",
                        "method": "GET",
                        "path": "/mock/slow"
                      },
                      {
                        "id": "slowB",
                        "type": "rest",
                        "connectionId": "thread-mock",
                        "method": "GET",
                        "path": "/mock/slow"
                      }
                    ]
                  }
                }
                """);

        JsonNode run = post("/api/workflows/serial-parallel-chain/runs", """
                {
                  "action": "start",
                  "input": {
                    "orderId": "1001",
                    "people": [ { "id": "p-1" }, { "id": "p-2" } ]
                  }
                }
                """);
        assertEquals("succeeded", run.path("status").asText(), run.toString());
        assertEquals("serial", run.path("context").path("steps").path("prepare").path("mode").asText());
        assertEquals("c-9", run.path("context").path("steps").path("prepare").path("steps").path("fetchOrder").path("body").path("customerId").asText());
        assertEquals("riley.chen@examplecorp.com", run.path("context").path("steps").path("fetchCustomer").path("body").path("email").asText());
        assertEquals("parallel", run.path("context").path("steps").path("slowPair").path("mode").asText());
        assertEquals("done", run.path("context").path("steps").path("slowPair").path("slowA").path("body").path("status").asText());
        assertEquals("done", run.path("context").path("steps").path("slowB").path("body").path("status").asText());
        assertEquals("parallel", run.path("context").path("steps").path("notifyEach").path("mode").asText());
        assertEquals(2, run.path("context").path("steps").path("notifyEach").path("completed").asInt());
        assertEquals("shp-p-1", run.path("context").path("steps").path("notifyEach").path("results").get(0).path("steps").path("notify").path("body").path("shipmentId").asText());
        assertEquals("shp-p-2", run.path("context").path("steps").path("notifyEach").path("results").get(1).path("steps").path("notify").path("body").path("shipmentId").asText());
        assertTrue(stepDuration(run, "slowPair") < 2000, "parallel slowPair took " + stepDuration(run, "slowPair") + "ms");

        JsonNode serial = post("/api/workflows/serial-slow-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("succeeded", serial.path("status").asText(), serial.toString());
        long serialDuration = stepDuration(serial, "slowA") + stepDuration(serial, "slowB");
        assertTrue(serialDuration >= 2200, "serial slow calls took " + serialDuration + "ms");

        JsonNode workflowParallel = post("/api/workflows/workflow-parallel-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("succeeded", workflowParallel.path("status").asText(), workflowParallel.toString());
        assertEquals("done", workflowParallel.path("context").path("steps").path("slowA").path("body").path("status").asText());
        assertEquals("done", workflowParallel.path("context").path("steps").path("slowB").path("body").path("status").asText());
        long workflowDuration = Math.max(stepDuration(workflowParallel, "slowA"), stepDuration(workflowParallel, "slowB"));
        assertTrue(workflowDuration < 2000, "workflow parallel calls took " + workflowDuration + "ms");
    }

    private long stepDuration(JsonNode run, String stepId) {
        for (JsonNode step : run.path("steps")) {
            if (stepId.equals(step.path("stepId").asText())) {
                return step.path("durationMs").asLong();
            }
        }
        throw new AssertionError("Missing step " + stepId + " in " + run);
    }

    @Test
    void supportsControlDataConnectorsAndRuntimeGuards() throws Exception {
        post("/api/connections", """
                {
                  "id": "extra-mock",
                  "name": "Extra mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/connections", """
                {
                  "id": "extra-files",
                  "name": "Extra files",
                  "kind": "file",
                  "config": { "root": "./data/test-files" }
                }
                """);
        post("/api/connections", """
                {
                  "id": "extra-h2",
                  "name": "Extra H2",
                  "kind": "h2",
                  "config": { "jdbcUrl": "jdbc:h2:mem:extraops;MODE=MySQL;DB_CLOSE_DELAY=-1", "username": "sa", "password": "" }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "extra-chain",
                  "name": "Extra chain",
                  "definition": {
                    "timeoutMs": 15000,
                    "input": { "required": ["orderId"], "properties": { "orderId": { "type": "string" } } },
                    "resilience": { "maxAttempts": 1 },
                    "steps": [
                      { "id": "pauseBriefly", "type": "delay", "delayMs": 20 },
                      {
                        "id": "guarded",
                        "type": "try",
                        "try": [
                          {
                            "id": "boom",
                            "type": "rest",
                            "connectionId": "extra-mock",
                            "method": "GET",
                            "path": "/mock/erp"
                          }
                        ],
                        "catch": [
                          {
                            "id": "recover",
                            "type": "rest",
                            "connectionId": "extra-mock",
                            "method": "GET",
                            "path": "/mock/status",
                            "query": { "value": "recovered" }
                          }
                        ],
                        "finally": [
                          { "id": "after", "type": "map", "value": { "done": true } }
                        ]
                      },
                      {
                        "id": "picked",
                        "type": "filter",
                        "items": "{{input.rows}}",
                        "where": { "path": "status", "equals": "open" }
                      },
                      { "id": "flat", "type": "flatten", "items": "{{input.nested}}" },
                      { "id": "grouped", "type": "groupBy", "items": "{{steps.picked}}", "by": "region" },
                      { "id": "total", "type": "aggregate", "items": "{{input.rows}}", "op": "sum", "path": "amount" },
                      { "id": "batches", "type": "chunk", "items": "{{input.rows}}", "size": 2 },
                      {
                        "id": "untilDone",
                        "type": "while",
                        "while": { "path": "steps.tick.body.status", "notEquals": "complete" },
                        "maxIterations": 5,
                        "steps": [
                          {
                            "id": "tick",
                            "type": "rest",
                            "connectionId": "extra-mock",
                            "method": "GET",
                            "path": "/mock/jobs/while-1"
                          }
                        ]
                      },
                      {
                        "id": "formCall",
                        "type": "rest",
                        "connectionId": "extra-mock",
                        "method": "POST",
                        "path": "/mock/form",
                        "form": { "orderId": "{{input.orderId}}" }
                      },
                      {
                        "id": "gql",
                        "type": "graphql",
                        "connectionId": "extra-mock",
                        "path": "/mock/graphql",
                        "graphql": "query { order }"
                      },
                      {
                        "id": "soapCall",
                        "type": "soap",
                        "connectionId": "extra-mock",
                        "path": "/mock/soap",
                        "body": "<Envelope/>"
                      },
                      {
                        "id": "downloadFile",
                        "type": "rest",
                        "connectionId": "extra-mock",
                        "method": "GET",
                        "path": "/mock/download",
                        "download": true
                      },
                      {
                        "id": "paged",
                        "type": "paginate",
                        "style": "page",
                        "connectionId": "extra-mock",
                        "method": "GET",
                        "path": "/mock/page-number",
                        "query": { "page": "{{page.number}}" },
                        "items": "body.items",
                        "pageSize": 2,
                        "maxPages": 5
                      },
                      {
                        "id": "saveFile",
                        "type": "file",
                        "connectionId": "extra-files",
                        "operation": "write",
                        "path": "order.json",
                        "content": { "orderId": "{{input.orderId}}" }
                      },
                      {
                        "id": "readFile",
                        "type": "file",
                        "connectionId": "extra-files",
                        "operation": "read",
                        "path": "order.json"
                      },
                      {
                        "id": "ensureTable",
                        "type": "h2",
                        "connectionId": "extra-h2",
                        "operation": "execute",
                        "sql": "CREATE TABLE IF NOT EXISTS orders (id VARCHAR(20) PRIMARY KEY, status VARCHAR(20))"
                      },
                      {
                        "id": "saveRows",
                        "type": "transaction",
                        "connectionId": "extra-h2",
                        "steps": [
                          {
                            "id": "upsertOrder",
                            "type": "h2",
                            "operation": "table",
                            "table": {
                              "action": "upsert",
                              "name": "orders",
                              "keys": ["id"],
                              "values": { "id": "{{input.orderId}}", "status": "open" }
                            }
                          },
                          {
                            "id": "markPaid",
                            "type": "h2",
                            "operation": "table",
                            "table": {
                              "action": "update",
                              "name": "orders",
                              "keys": ["id"],
                              "values": [ { "id": "{{input.orderId}}", "status": "paid" } ]
                            }
                          }
                        ]
                      }
                    ]
                  }
                }
                """);

        ResponseEntity<String> invalid = postEntity("/api/workflows/extra-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals(400, invalid.getStatusCode().value());

        JsonNode run = post("/api/workflows/extra-chain/runs", """
                {
                  "action": "start",
                  "input": {
                    "orderId": "1001",
                    "rows": [
                      { "id": "1", "status": "open", "region": "east", "amount": 10 },
                      { "id": "2", "status": "closed", "region": "west", "amount": 5 },
                      { "id": "3", "status": "open", "region": "east", "amount": 7 }
                    ],
                    "nested": [ [1, 2], [3] ]
                  }
                }
                """);
        assertEquals("succeeded", run.path("status").asText(), run.toString());
        assertEquals(true, run.path("context").path("steps").path("guarded").path("caught").asBoolean());
        assertEquals("recovered", run.path("context").path("steps").path("recover").path("body").path("status").asText());
        assertEquals(2, run.path("context").path("steps").path("picked").size());
        assertEquals(3, run.path("context").path("steps").path("flat").size());
        assertEquals(22, run.path("context").path("steps").path("total").path("value").asInt());
        assertEquals(2, run.path("context").path("steps").path("batches").path("count").asInt());
        assertEquals("complete", run.path("context").path("steps").path("tick").path("body").path("status").asText());
        assertEquals("1001", run.path("context").path("steps").path("formCall").path("body").path("orderId").asText());
        assertEquals("query { order }", run.path("context").path("steps").path("gql").path("body").path("data").path("echo").asText());
        assertEquals("ok", run.path("context").path("steps").path("soapCall").path("body").path("Envelope").path("Body").path("Result").asText());
        assertEquals(14, run.path("context").path("steps").path("downloadFile").path("size").asInt());
        assertEquals(4, run.path("context").path("steps").path("paged").path("count").asInt());
        assertEquals("1001", run.path("context").path("steps").path("readFile").path("json").path("orderId").asText());
        assertEquals(true, run.path("context").path("steps").path("saveRows").path("committed").asBoolean());

        post("/api/workflows", """
                {
                  "id": "wait-chain",
                  "definition": {
                    "steps": [
                      { "id": "hold", "type": "wait" },
                      { "id": "afterWait", "type": "map", "value": { "ticket": "{{steps.hold.callback.ticket}}" } }
                    ]
                  }
                }
                """);
        JsonNode waiting = post("/api/workflows/wait-chain/runs", "{ \"action\": \"start\", \"async\": true, \"input\": {} }");
        JsonNode paused = waitForStatus(waiting.path("id").asText(), "paused");
        assertEquals("paused", paused.path("status").asText());
        JsonNode resumed = post("/api/runs/" + waiting.path("id").asText(), "{ \"action\": \"callback\", \"payload\": { \"ticket\": \"cb-9\" } }");
        assertEquals("succeeded", resumed.path("status").asText(), resumed.toString());
        assertEquals("cb-9", resumed.path("context").path("steps").path("afterWait").path("ticket").asText(), resumed.toString());

        post("/api/workflows", """
                {
                  "id": "timeout-chain",
                  "definition": {
                    "timeoutMs": 30,
                    "steps": [
                      { "id": "slow", "type": "delay", "delayMs": 80 },
                      { "id": "after", "type": "map", "value": { "ok": true } }
                    ]
                  }
                }
                """);
        JsonNode timedOut = post("/api/workflows/timeout-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("failed", timedOut.path("status").asText());
        assertEquals("Workflow timed out", timedOut.path("error").asText());
    }

    @Test
    void supportsWebhookAuthCancelWaitTimeoutGraphqlErrorsAndJdbcPool() throws Exception {
        post("/api/connections", """
                {
                  "id": "guard-mock",
                  "name": "Guard mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" }, "poolSize": 2 }
                }
                """.formatted(port));
        post("/api/connections", """
                {
                  "id": "guard-h2",
                  "name": "Guard H2",
                  "kind": "h2",
                  "config": {
                    "jdbcUrl": "jdbc:h2:mem:guardpool;MODE=MySQL;DB_CLOSE_DELAY=-1",
                    "username": "sa",
                    "password": "",
                    "poolSize": 2
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "hook-secret-chain",
                  "definition": {
                    "trigger": {
                      "webhook": {
                        "auth": { "type": "sharedSecret", "header": "X-Chainline-Secret", "secret": "hook-secret" }
                      }
                    },
                    "steps": [
                      { "id": "echo", "type": "map", "value": { "orderId": "{{input.orderId}}" } }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "hook-hmac-chain",
                  "definition": {
                    "trigger": {
                      "webhook": {
                        "auth": { "type": "hmac", "secret": "hmac-secret" }
                      }
                    },
                    "steps": [
                      { "id": "echo", "type": "map", "value": { "ok": true } }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "cancel-chain",
                  "definition": {
                    "steps": [
                      { "id": "slow", "type": "delay", "delayMs": 400 },
                      { "id": "after", "type": "map", "value": { "ok": true } }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "wait-timeout-chain",
                  "definition": {
                    "steps": [
                      { "id": "hold", "type": "wait", "timeoutMs": 80 }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "graphql-error-chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1 },
                    "steps": [
                      {
                        "id": "gql",
                        "type": "graphql",
                        "connectionId": "guard-mock",
                        "path": "/mock/graphql",
                        "graphql": "query { fail }"
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "pool-chain",
                  "definition": {
                    "steps": [
                      {
                        "id": "ensure",
                        "type": "h2",
                        "connectionId": "guard-h2",
                        "operation": "execute",
                        "sql": "CREATE TABLE IF NOT EXISTS items (id VARCHAR(20) PRIMARY KEY)"
                      },
                      {
                        "id": "insert",
                        "type": "h2",
                        "connectionId": "guard-h2",
                        "operation": "table",
                        "table": { "action": "insert", "name": "items", "values": { "id": "1" } }
                      },
                      {
                        "id": "read",
                        "type": "h2",
                        "connectionId": "guard-h2",
                        "operation": "table",
                        "table": { "action": "select", "name": "items" }
                      }
                    ]
                  }
                }
                """);

        ResponseEntity<String> denied = postEntity("/api/hooks/hook-secret-chain", "{ \"orderId\": \"1001\" }");
        assertEquals(401, denied.getStatusCode().value());

        HttpHeaders secretHeaders = new HttpHeaders();
        secretHeaders.setContentType(MediaType.APPLICATION_JSON);
        secretHeaders.set("X-Chainline-Secret", "hook-secret");
        JsonNode hooked = mapper.readTree(rest.postForEntity(
                "/api/hooks/hook-secret-chain",
                new HttpEntity<>("{ \"orderId\": \"1001\" }", secretHeaders),
                String.class).getBody());
        assertEquals("succeeded", hooked.path("status").asText(), hooked.toString());
        assertEquals("1001", hooked.path("context").path("steps").path("echo").path("orderId").asText());

        String hmacBody = "{ \"ok\": true }";
        ResponseEntity<String> hmacDenied = postEntity("/api/hooks/hook-hmac-chain", hmacBody);
        assertEquals(401, hmacDenied.getStatusCode().value());
        HttpHeaders hmacHeaders = new HttpHeaders();
        hmacHeaders.setContentType(MediaType.APPLICATION_JSON);
        hmacHeaders.set("X-Hub-Signature-256", "sha256=" + hmacHex("hmac-secret", hmacBody));
        JsonNode hmacRun = mapper.readTree(rest.postForEntity(
                "/api/hooks/hook-hmac-chain",
                new HttpEntity<>(hmacBody, hmacHeaders),
                String.class).getBody());
        assertEquals("succeeded", hmacRun.path("status").asText(), hmacRun.toString());

        JsonNode started = post("/api/workflows/cancel-chain/runs", "{ \"action\": \"start\", \"async\": true, \"input\": {} }");
        JsonNode cancelAck = post("/api/runs/" + started.path("id").asText(), "{ \"action\": \"cancel\" }");
        assertTrue(cancelAck.path("cancelRequested").asBoolean() || "cancelled".equals(cancelAck.path("status").asText()));
        JsonNode cancelled = waitForStatus(started.path("id").asText(), "cancelled");
        assertEquals("cancelled", cancelled.path("status").asText());
        assertEquals("Run cancelled", cancelled.path("error").asText());

        JsonNode waiting = post("/api/workflows/wait-timeout-chain/runs", "{ \"action\": \"start\", \"async\": true, \"input\": {} }");
        JsonNode waitFailed = waitForStatus(waiting.path("id").asText(), "failed");
        assertEquals("Wait timed out", waitFailed.path("error").asText());

        JsonNode graphqlFailed = post("/api/workflows/graphql-error-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("failed", graphqlFailed.path("status").asText());
        assertEquals("GraphQL errors", graphqlFailed.path("error").asText());

        JsonNode pooled = post("/api/workflows/pool-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("succeeded", pooled.path("status").asText(), pooled.toString());
        assertEquals(1, pooled.path("context").path("steps").path("read").path("rowCount").asInt());
        post("/api/workflows", """
                {
                  "id": "pool-read-chain",
                  "definition": {
                    "steps": [
                      {
                        "id": "read",
                        "type": "h2",
                        "connectionId": "guard-h2",
                        "operation": "table",
                        "table": { "action": "select", "name": "items" }
                      }
                    ]
                  }
                }
                """);
        JsonNode pooledAgain = post("/api/workflows/pool-read-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("succeeded", pooledAgain.path("status").asText(), pooledAgain.toString());
        assertEquals(1, pooledAgain.path("context").path("steps").path("read").path("rowCount").asInt());
    }

    private String hmacHex(String secret, String body) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(mac.doFinal(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test
    void auditsStepInputAndOutputAndRedactsSecrets() throws Exception {
        post("/api/connections", """
                {
                  "id": "audit-mock",
                  "name": "Audit mock",
                  "kind": "rest",
                  "config": {
                    "baseUrl": "http://127.0.0.1:%d",
                    "auth": { "type": "bearer", "token": "super-secret-token" }
                  }
                }
                """.formatted(port));
        post("/api/workflows", """
                {
                  "id": "audit-chain",
                  "name": "Audit chain",
                  "definition": {
                    "steps": [
                      {
                        "id": "fetchOrder",
                        "type": "rest",
                        "connectionId": "audit-mock",
                        "method": "GET",
                        "path": "/mock/orders/{{input.orderId}}",
                        "headers": { "Authorization": "Bearer step-secret", "X-Trace": "trace-1" }
                      }
                    ]
                  }
                }
                """);

        JsonNode run = post("/api/workflows/audit-chain/runs", """
                { "action": "start", "input": { "orderId": "1001", "password": "run-secret" } }
                """);
        assertEquals("succeeded", run.path("status").asText());
        assertEquals("", run.path("input").path("password").asText());
        assertFalse(run.toString().contains("run-secret"));
        assertFalse(run.toString().contains("step-secret"));
        assertEquals("trace-1", run.path("steps").get(0).path("input").path("headers").path("X-Trace").asText());

        JsonNode audit = mapper.readTree(rest.getForObject("/api/audit/runs/" + run.path("id").asText(), String.class));
        String auditText = audit.toString();
        assertTrue(auditText.contains("step.start"));
        assertTrue(auditText.contains("step.succeed"));
        assertTrue(auditText.contains("\"orderId\":\"1001\"") || auditText.contains("\"orderId\": \"1001\""));
        assertFalse(auditText.contains("run-secret"));
        assertFalse(auditText.contains("step-secret"));
        assertFalse(auditText.contains("super-secret-token"));
    }

    @Test
    void failsSoapFaultAndSupportsRefreshTokenAndJwtBearer() throws Exception {
        post("/api/connections", """
                {
                  "id": "auth-mock",
                  "name": "Auth mock",
                  "kind": "rest",
                  "config": { "baseUrl": "http://127.0.0.1:%d", "auth": { "type": "none" } }
                }
                """.formatted(port));
        post("/api/connections", """
                {
                  "id": "refresh-mock",
                  "name": "Refresh mock",
                  "kind": "rest",
                  "config": {
                    "baseUrl": "http://127.0.0.1:%d",
                    "auth": {
                      "type": "oauth2RefreshToken",
                      "tokenUrl": "http://127.0.0.1:%d/mock/token",
                      "clientId": "chainline",
                      "clientSecret": "secret",
                      "refreshToken": "refresh-1"
                    }
                  }
                }
                """.formatted(port, port));
        post("/api/connections", """
                {
                  "id": "jwt-mock",
                  "name": "JWT mock",
                  "kind": "rest",
                  "config": {
                    "baseUrl": "http://127.0.0.1:%d",
                    "auth": {
                      "type": "jwtBearer",
                      "tokenUrl": "http://127.0.0.1:%d/mock/token",
                      "issuer": "chainline",
                      "subject": "chainline",
                      "audience": "http://127.0.0.1:%d/mock/token",
                      "algorithm": "HS256",
                      "signingKey": "jwt-secret"
                    }
                  }
                }
                """.formatted(port, port, port));
        post("/api/workflows", """
                {
                  "id": "soap-fault-chain",
                  "definition": {
                    "resilience": { "maxAttempts": 1 },
                    "steps": [
                      {
                        "id": "soapCall",
                        "type": "soap",
                        "connectionId": "auth-mock",
                        "path": "/mock/soap-fault",
                        "body": "<Envelope/>"
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "refresh-auth-chain",
                  "definition": {
                    "steps": [
                      {
                        "id": "secure",
                        "type": "rest",
                        "connectionId": "refresh-mock",
                        "method": "GET",
                        "path": "/mock/secure"
                      }
                    ]
                  }
                }
                """);
        post("/api/workflows", """
                {
                  "id": "jwt-auth-chain",
                  "definition": {
                    "steps": [
                      {
                        "id": "secure",
                        "type": "rest",
                        "connectionId": "jwt-mock",
                        "method": "GET",
                        "path": "/mock/secure"
                      }
                    ]
                  }
                }
                """);

        JsonNode soapFailed = post("/api/workflows/soap-fault-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("failed", soapFailed.path("status").asText());
        assertEquals("SOAP Fault", soapFailed.path("error").asText());

        JsonNode refreshed = post("/api/workflows/refresh-auth-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("succeeded", refreshed.path("status").asText(), refreshed.toString());
        assertEquals("refresh-access", refreshed.path("context").path("steps").path("secure").path("body").path("access").asText());

        JsonNode jwt = post("/api/workflows/jwt-auth-chain/runs", "{ \"action\": \"start\", \"input\": {} }");
        assertEquals("succeeded", jwt.path("status").asText(), jwt.toString());
        assertEquals("jwt-access", jwt.path("context").path("steps").path("secure").path("body").path("access").asText());
    }

    @Test
    void localVariablesAndUnitDelays() throws Exception {
        post("/api/workflows", """
                {
                  "id": "vars-and-delay",
                  "definition": {
                    "variables": { "region": "east", "pause": "200ms" },
                    "steps": [
                      {
                        "id": "remember",
                        "type": "set",
                        "variables": { "orderId": "{{input.orderId}}", "label": "{{vars.region}}" }
                      },
                      { "id": "pause", "type": "delay", "delay": "{{vars.pause}}" },
                      {
                        "id": "shape",
                        "type": "map",
                        "value": { "orderId": "{{vars.orderId}}", "label": "{{vars.label}}" }
                      }
                    ]
                  }
                }
                """);
        JsonNode run = post("/api/workflows/vars-and-delay/runs", """
                { "action": "start", "input": { "orderId": "1001" } }
                """);
        assertEquals("succeeded", run.path("status").asText(), run.toString());
        assertEquals("1001", run.path("context").path("vars").path("orderId").asText());
        assertEquals("east", run.path("context").path("steps").path("shape").path("label").asText());
        assertEquals(200, run.path("context").path("steps").path("pause").path("delayedMs").asInt());
    }

    private JsonNode waitForStatus(String runId, String status) throws Exception {
        for (int i = 0; i < 60; i++) {
            JsonNode run = mapper.readTree(rest.getForObject("/api/runs/" + runId, String.class));
            if (status.equals(run.path("status").asText())) {
                return run;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Run " + runId + " did not reach status " + status);
    }

    private JsonNode post(String path, String body) throws Exception {
        ResponseEntity<String> response = postEntity(path, body);
        return mapper.readTree(response.getBody() == null ? "{}" : response.getBody());
    }

    private ResponseEntity<String> postEntity(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }
}
