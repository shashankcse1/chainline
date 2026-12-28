package com.chainline.store;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RunStepRepository extends JpaRepository<RunStepEntity, String> {
    List<RunStepEntity> findByRunIdOrderByStartedAtAsc(String runId);

    Optional<RunStepEntity> findByRunIdAndStepId(String runId, String stepId);
}
