package com.chainline.audit;

import com.chainline.domain.Ids;
import com.chainline.domain.Jsons;
import com.chainline.store.AuditEventEntity;
import com.chainline.store.AuditEventRepository;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
    private final AuditEventRepository repository;
    private final Jsons jsons;

    public AuditService(AuditEventRepository repository, Jsons jsons) {
        this.repository = repository;
        this.jsons = jsons;
    }

    public void record(String action, String entityType, String entityId, String runId, Map<String, ?> detail) {
        AuditEventEntity event = new AuditEventEntity();
        event.setId(Ids.next("aud"));
        event.setAt(Instant.now());
        event.setActor("api");
        event.setAction(action);
        event.setEntityType(entityType);
        event.setEntityId(entityId);
        event.setRunId(runId);
        event.setDetailJson(detail == null ? null : jsons.write(detail));
        repository.save(event);
    }
}
