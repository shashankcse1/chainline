package com.chainline.store;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditEventRepository extends JpaRepository<AuditEventEntity, String> {
    List<AuditEventEntity> findTop200ByOrderByAtDesc();

    List<AuditEventEntity> findByRunIdOrderByAtAsc(String runId);
}
