package com.chainline.audit;

import com.chainline.domain.Ids;
import com.chainline.domain.Jsons;
import com.chainline.domain.SecretRedactor;
import com.chainline.store.AuditEventEntity;
import com.chainline.store.AuditEventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private static final int MAX_DETAIL_CHARS = 16_384;

    private final AuditEventRepository repository;
    private final MysqlAuditStore mysql;
    private final Jsons jsons;
    private final SecretRedactor redactor;

    public AuditService(AuditEventRepository repository, MysqlAuditStore mysql, Jsons jsons, SecretRedactor redactor) {
        this.repository = repository;
        this.mysql = mysql;
        this.jsons = jsons;
        this.redactor = redactor;
    }

    public String storeName() {
        return mysql.enabled() ? "mysql" : "h2";
    }

    public boolean storeReady() {
        try {
            if (mysql.enabled()) {
                return mysql.ready();
            }
            repository.count();
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public java.util.List<com.fasterxml.jackson.databind.node.ObjectNode> listRecent(int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 200 : limit, 200));
        int safeOffset = Math.max(0, offset);
        java.util.List<AuditEventEntity> events = mysql.enabled()
                ? mysql.recent(safeLimit, safeOffset)
                : repository.findAll(org.springframework.data.domain.Sort.by(
                                org.springframework.data.domain.Sort.Direction.DESC, "at"))
                        .stream()
                        .skip(safeOffset)
                        .limit(safeLimit)
                        .toList();
        return events.stream().map(this::view).toList();
    }

    public java.util.List<com.fasterxml.jackson.databind.node.ObjectNode> listForRun(String runId) {
        java.util.List<AuditEventEntity> events = mysql.enabled()
                ? mysql.forRun(runId)
                : repository.findByRunIdOrderByAtAsc(runId);
        return events.stream().map(this::view).toList();
    }

    private com.fasterxml.jackson.databind.node.ObjectNode view(AuditEventEntity event) {
        com.fasterxml.jackson.databind.node.ObjectNode node = jsons.mapper().createObjectNode();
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

    public void record(String action, String entityType, String entityId, String runId, Object detail) {
        JsonNode source = detail == null
                ? jsons.mapper().nullNode()
                : detail instanceof JsonNode node ? node : jsons.toNode(detail);
        JsonNode redacted = redactor.redactPayload(source);
        String detailJson = trim(redacted);

        AuditEventEntity event = new AuditEventEntity();
        event.setId(Ids.next("aud"));
        event.setAt(Instant.now());
        event.setActor(AuditContext.actor());
        event.setAction(action);
        event.setEntityType(entityType);
        event.setEntityId(entityId);
        event.setRunId(runId);
        event.setDetailJson(detailJson);
        if (mysql.enabled()) {
            mysql.save(event);
        } else {
            repository.save(event);
        }

        log.info(
                "audit action={} entityType={} entityId={} runId={} detail={}",
                action,
                entityType,
                entityId,
                runId,
                detailJson);
    }

    private String trim(JsonNode redacted) {
        String detailJson = jsons.write(redacted);
        if (detailJson.length() <= MAX_DETAIL_CHARS) {
            return detailJson;
        }
        var truncated = jsons.mapper().createObjectNode();
        truncated.put("truncated", true);
        truncated.put("preview", detailJson.substring(0, MAX_DETAIL_CHARS));
        return jsons.write(truncated);
    }
}
