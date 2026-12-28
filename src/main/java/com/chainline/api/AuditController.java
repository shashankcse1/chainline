package com.chainline.api;

import com.chainline.domain.Jsons;
import com.chainline.domain.SecretRedactor;
import com.chainline.store.AuditEventRepository;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/audit")
public class AuditController {
    private final AuditEventRepository repository;
    private final Jsons jsons;
    private final SecretRedactor redactor;

    public AuditController(AuditEventRepository repository, Jsons jsons, SecretRedactor redactor) {
        this.repository = repository;
        this.jsons = jsons;
        this.redactor = redactor;
    }

    @GetMapping
    public List<ObjectNode> list() {
        return repository.findTop200ByOrderByAtDesc().stream().map(this::view).toList();
    }

    @GetMapping("/runs/{runId}")
    public List<ObjectNode> forRun(@PathVariable String runId) {
        return repository.findByRunIdOrderByAtAsc(runId).stream().map(this::view).toList();
    }

    private ObjectNode view(com.chainline.store.AuditEventEntity event) {
        ObjectNode node = jsons.mapper().createObjectNode();
        node.put("id", event.getId());
        node.put("at", event.getAt().toString());
        node.put("actor", event.getActor());
        node.put("action", event.getAction());
        node.put("entityType", event.getEntityType());
        node.put("entityId", event.getEntityId());
        node.put("runId", event.getRunId());
        node.set("detail", redactor.redactPayload(jsons.read(event.getDetailJson())));
        return node;
    }
}
