package com.chainline.store;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RunRepository extends JpaRepository<RunEntity, String> {
    Optional<RunEntity> findByIdempotencyKey(String idempotencyKey);

    List<RunEntity> findTop100ByOrderByStartedAtDesc();

    List<RunEntity> findByStatus(String status);
}
