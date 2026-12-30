package com.chainline.api;

import com.chainline.engine.ChainEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/runs")
public class RunController {
    private final ChainEngine engine;

    public RunController(ChainEngine engine) {
        this.engine = engine;
    }

    @GetMapping
    public List<ObjectNode> list(
            @RequestParam(required = false) String workflowId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false, defaultValue = "100") int limit,
            @RequestParam(required = false, defaultValue = "0") int offset) {
        return engine.listRuns(workflowId, status, limit, offset);
    }

    @GetMapping("/{id}")
    public ObjectNode get(@PathVariable String id) {
        return engine.getRun(id);
    }

    @PostMapping
    public ResponseEntity<JsonNode> control(@RequestBody JsonNode body) {
        var response = engine.controlResponse(body == null ? JsonNodeFactory.instance.objectNode() : body);
        return ResponseEntity.status(response.httpStatus()).body(response.body());
    }

    @PostMapping("/{id}")
    public ResponseEntity<JsonNode> controlRun(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        ObjectNode request = body instanceof ObjectNode object
                ? object.deepCopy()
                : JsonNodeFactory.instance.objectNode();
        request.put("runId", id);
        var response = engine.controlResponse(request);
        return ResponseEntity.status(response.httpStatus()).body(response.body());
    }
}
