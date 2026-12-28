package com.chainline.api;

import com.chainline.engine.SchemaService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SchemaController {
    private final SchemaService schema;

    public SchemaController(SchemaService schema) {
        this.schema = schema;
    }

    @GetMapping("/api/schema")
    public ObjectNode schema() {
        return schema.schema();
    }
}
