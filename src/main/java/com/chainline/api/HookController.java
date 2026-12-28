package com.chainline.api;

import com.chainline.engine.ChainEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/hooks")
public class HookController {
    private final ChainEngine engine;

    public HookController(ChainEngine engine) {
        this.engine = engine;
    }

    @PostMapping("/{workflowId}")
    public ResponseEntity<JsonNode> hook(@PathVariable String workflowId, @RequestBody(required = false) JsonNode body) {
        var response = engine.startFromHookResponse(
                workflowId, body == null ? JsonNodeFactory.instance.objectNode() : body);
        return ResponseEntity.status(response.httpStatus()).body(response.body());
    }
}
