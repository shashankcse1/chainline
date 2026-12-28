package com.chainline.api;

import com.chainline.engine.CatalogService;
import com.chainline.store.ScriptEntity;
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
@RequestMapping("/api/scripts")
public class ScriptController {
    private final CatalogService catalog;

    public ScriptController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping
    public List<ScriptEntity> list() {
        return catalog.listScripts();
    }

    @GetMapping("/{id}")
    public ScriptEntity get(@PathVariable String id) {
        return catalog.requireScript(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ScriptEntity create(@RequestBody JsonNode body) {
        return catalog.saveScript(body, true);
    }

    @PutMapping("/{id}")
    public ScriptEntity update(@PathVariable String id, @RequestBody JsonNode body) {
        if (body instanceof ObjectNode object) {
            object.put("id", id);
        }
        return catalog.saveScript(body, false);
    }

    @DeleteMapping("/{id}")
    public Map<String, String> delete(@PathVariable String id) {
        catalog.deleteScript(id);
        return Map.of("deleted", id);
    }
}
