package com.chainline.api;

import com.chainline.engine.CatalogService;
import com.chainline.engine.ChainEngine;
import com.chainline.engine.DryRunService;
import com.chainline.engine.WorkflowValidator;
import com.chainline.domain.Jsons;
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
    private final WorkflowValidator validator;
    private final DryRunService dryRuns;
    private final Jsons jsons;

    public WorkflowController(
            CatalogService catalog,
            ChainEngine engine,
            WorkflowValidator validator,
            DryRunService dryRuns,
            Jsons jsons) {
        this.catalog = catalog;
        this.engine = engine;
        this.validator = validator;
        this.dryRuns = dryRuns;
        this.jsons = jsons;
    }

    @GetMapping
    public List<ObjectNode> list() {
        return catalog.listWorkflows();
    }

    @PostMapping("/validate")
    public ObjectNode validateBody(@RequestBody JsonNode body) {
        JsonNode definition = body != null && body.has("definition") ? body.get("definition") : body;
        return validator.validate(definition, true);
    }

    @GetMapping("/{id}")
    public ObjectNode get(@PathVariable String id) {
        return catalog.getWorkflow(id);
    }

    @PostMapping("/{id}/validate")
    public ObjectNode validateSaved(@PathVariable String id) {
        return validator.validate(jsons.read(catalog.requireWorkflow(id).getDefinitionJson()), true);
    }

    @PostMapping("/{id}/dry-run")
    public ObjectNode dryRun(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        return dryRuns.dryRun(id, body == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : body);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ObjectNode create(@RequestBody JsonNode body) {
        return catalog.saveWorkflow(body, true);
    }

    @PutMapping("/{id}")
    public ObjectNode update(@PathVariable String id, @RequestBody JsonNode body) {
        if (!(body instanceof ObjectNode object)) {
            throw new ApiException(400, "Request body must be an object");
        }
        object.put("id", id);
        return catalog.saveWorkflow(object, false);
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
