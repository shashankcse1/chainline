package com.chainline.api;

import com.chainline.engine.ChainEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/hooks")
public class HookController {
    private final ChainEngine engine;
    private final ObjectMapper mapper;

    public HookController(ChainEngine engine, ObjectMapper mapper) {
        this.engine = engine;
        this.mapper = mapper;
    }

    @PostMapping("/{workflowId}")
    public ResponseEntity<JsonNode> hook(@PathVariable String workflowId, HttpServletRequest request) throws Exception {
        byte[] raw = request.getInputStream().readAllBytes();
        JsonNode body = raw.length == 0 ? JsonNodeFactory.instance.objectNode() : mapper.readTree(raw);
        var response = engine.startFromHookResponse(workflowId, body, request::getHeader, raw);
        return ResponseEntity.status(response.httpStatus()).body(response.body());
    }
}
