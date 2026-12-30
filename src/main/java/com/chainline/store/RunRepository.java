package com.chainline.store;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RunRepository extends JpaRepository<RunEntity, String> {
    Optional<RunEntity> findByWorkflowIdAndIdempotencyKey(String workflowId, String idempotencyKey);

    List<RunEntity> findAllByOrderByStartedAtDesc();

    List<RunEntity> findByWorkflowIdOrderByStartedAtDesc(String workflowId);

    List<RunEntity> findByStatusOrderByStartedAtDesc(String status);

    List<RunEntity> findByWorkflowIdAndStatusOrderByStartedAtDesc(String workflowId, String status);

    List<RunEntity> findByWorkflowId(String workflowId);

    List<RunEntity> findByStatus(String status);
}
