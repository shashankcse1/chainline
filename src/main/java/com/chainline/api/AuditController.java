package com.chainline.api;

import com.chainline.audit.AuditService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/audit")
public class AuditController {
    private final AuditService audit;

    public AuditController(AuditService audit) {
        this.audit = audit;
    }

    @GetMapping
    public List<ObjectNode> list(
            @RequestParam(required = false, defaultValue = "200") int limit,
            @RequestParam(required = false, defaultValue = "0") int offset) {
        return audit.listRecent(limit, offset);
    }

    @GetMapping("/runs/{runId}")
    public List<ObjectNode> forRun(@PathVariable String runId) {
        return audit.listForRun(runId);
    }
}
