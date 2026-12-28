package com.chainline.api;

import com.chainline.config.ChainlineProperties;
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
    private final ChainlineProperties properties;

    public HookController(ChainEngine engine, ObjectMapper mapper, ChainlineProperties properties) {
        this.engine = engine;
        this.mapper = mapper;
        this.properties = properties;
    }

    @PostMapping("/{workflowId}")
    public ResponseEntity<JsonNode> hook(@PathVariable String workflowId, HttpServletRequest request) throws Exception {
        byte[] raw = request.getInputStream().readNBytes(properties.getMaxPayloadBytes() + 1);
        if (raw.length > properties.getMaxPayloadBytes()) {
            throw new ApiException(413, "Request body exceeded size limit");
        }
        JsonNode body = raw.length == 0 ? JsonNodeFactory.instance.objectNode() : mapper.readTree(raw);
        var response = engine.startFromHookResponse(workflowId, body, request::getHeader, raw);
        return ResponseEntity.status(response.httpStatus()).body(response.body());
    }
}
