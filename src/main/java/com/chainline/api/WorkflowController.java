package com.chainline.api;

import com.chainline.engine.CatalogService;
import com.chainline.engine.ChainEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/workflows")
public class WorkflowController {
    private final CatalogService catalog;
    private final ChainEngine engine;

    public WorkflowController(CatalogService catalog, ChainEngine engine) {
        this.catalog = catalog;
        this.engine = engine;
    }

    @GetMapping
    public List<ObjectNode> list() {
        return catalog.listWorkflows();
    }

    @GetMapping("/{id}")
    public ObjectNode get(@PathVariable String id) {
        return catalog.getWorkflow(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ObjectNode create(@RequestBody JsonNode body) {
        return catalog.saveWorkflow(body, true);
    }

    @PutMapping("/{id}")
    public ObjectNode update(@PathVariable String id, @RequestBody JsonNode body) {
        if (body instanceof ObjectNode object) {
            object.put("id", id);
        }
        return catalog.saveWorkflow(body, false);
    }

    @DeleteMapping("/{id}")
    public Map<String, String> delete(@PathVariable String id) {
        catalog.deleteWorkflow(id);
        return Map.of("deleted", id);
    }

    @PostMapping("/{id}/runs")
    public ResponseEntity<JsonNode> run(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        var response = engine.handleWorkflowRunResponse(
                id, body == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : body);
        return ResponseEntity.status(response.httpStatus()).body(response.body());
    }
}
