package com.chainline.api;

import com.chainline.engine.CatalogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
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
@RequestMapping("/api/connections")
public class ConnectionController {
    private final CatalogService catalog;

    public ConnectionController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping
    public List<ObjectNode> list() {
        return catalog.listConnections();
    }

    @GetMapping("/{id}")
    public ObjectNode get(@PathVariable String id) {
        return catalog.getConnection(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ObjectNode create(@RequestBody JsonNode body) {
        return catalog.saveConnection(body, true);
    }

    @PutMapping("/{id}")
    public ObjectNode update(@PathVariable String id, @RequestBody JsonNode body) {
        if (body instanceof ObjectNode object) {
            object.put("id", id);
        }
        return catalog.saveConnection(body, false);
    }

    @DeleteMapping("/{id}")
    public Map<String, String> delete(@PathVariable String id) {
        catalog.deleteConnection(id);
        return Map.of("deleted", id);
    }

    @PostMapping("/{id}/test")
    public ObjectNode test(@PathVariable String id) {
        return catalog.testConnection(id);
    }
}
