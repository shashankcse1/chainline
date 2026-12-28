package com.chainline.engine;

import com.chainline.audit.AuditContext;
import com.chainline.config.ChainlineProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class WorkflowScheduler {
    private static final Logger log = LoggerFactory.getLogger(WorkflowScheduler.class);
    private final CatalogService catalog;
    private final ChainEngine engine;
    private final ChainlineProperties properties;
    private final Map<String, Instant> lastStarted = new ConcurrentHashMap<>();

    public WorkflowScheduler(CatalogService catalog, ChainEngine engine, ChainlineProperties properties) {
        this.catalog = catalog;
        this.engine = engine;
        this.properties = properties;
    }

    @Scheduled(fixedDelay = 5000)
    public void tick() {
        if (!properties.isSchedulerEnabled()) {
            return;
        }
        AuditContext.set("scheduler");
        try {
            tickSchedules();
        } finally {
            AuditContext.clear();
        }
    }

    private void tickSchedules() {
        Instant now = Instant.now();
        for (ObjectNode workflow : catalog.listWorkflows()) {
            if (!workflow.path("enabled").asBoolean(true)) {
                continue;
            }
            JsonNode schedule = workflow.path("definition").path("trigger").path("schedule");
            long everyMs = schedule.path("everyMs").asLong(0);
            if (everyMs < 1000) {
                continue;
            }
            String id = workflow.path("id").asText();
            Instant previous = lastStarted.get(id);
            if (previous != null && previous.plusMillis(everyMs).isAfter(now)) {
                continue;
            }
            lastStarted.put(id, now);
            try {
                ObjectNode request = workflow.objectNode();
                request.put("action", "start");
                request.put("async", true);
                request.set("input", schedule.has("input") ? schedule.get("input") : workflow.objectNode());
                engine.start(id, request);
            } catch (Exception ex) {
                log.warn("Scheduled workflow {} did not start: {}", id, ex.getMessage());
            }
        }
    }
}
