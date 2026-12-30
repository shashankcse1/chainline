package com.chainline.api;

import com.chainline.audit.AuditService;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private final DataSource dataSource;
    private final AuditService audit;

    public HealthController(DataSource dataSource, AuditService audit) {
        this.dataSource = dataSource;
        this.audit = audit;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("service", "chainline");
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.isValid(2)) {
                body.put("status", "unavailable");
                body.put("database", "down");
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
            }
        } catch (Exception ex) {
            body.put("status", "unavailable");
            body.put("database", "down");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
        body.put("database", "up");
        body.put("audit", audit.storeName());
        if (!audit.storeReady()) {
            body.put("status", "unavailable");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }
        body.put("status", "ok");
        return ResponseEntity.ok(body);
    }
}
