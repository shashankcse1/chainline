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
    private final Jsons jsons;
    private final SecretRedactor redactor;

    public AuditService(AuditEventRepository repository, Jsons jsons, SecretRedactor redactor) {
        this.repository = repository;
        this.jsons = jsons;
        this.redactor = redactor;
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
        repository.save(event);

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
