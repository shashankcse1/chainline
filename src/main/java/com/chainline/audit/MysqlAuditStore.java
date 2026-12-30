package com.chainline.audit;

import com.chainline.store.AuditEventEntity;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MysqlAuditStore {
    private final String url;
    private final String username;
    private final String password;

    public MysqlAuditStore(
            @Value("${chainline.audit.url:}") String url,
            @Value("${chainline.audit.username:chainline}") String username,
            @Value("${chainline.audit.password:}") String password) {
        this.url = url == null ? "" : url.trim();
        this.username = username;
        this.password = password;
        if (enabled()) {
            initialize();
        }
    }

    public boolean enabled() {
        return !url.isBlank();
    }

    public boolean ready() {
        if (!enabled()) {
            return true;
        }
        try (Connection connection = open()) {
            return connection.isValid(2);
        } catch (Exception ex) {
            return false;
        }
    }

    public void save(AuditEventEntity event) {
        String sql = """
                INSERT INTO audit_events (id, at, actor, action, entity_type, entity_id, run_id, detail_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, event.getId());
            statement.setTimestamp(2, Timestamp.from(event.getAt()));
            statement.setString(3, event.getActor());
            statement.setString(4, event.getAction());
            statement.setString(5, event.getEntityType());
            statement.setString(6, event.getEntityId());
            statement.setString(7, event.getRunId());
            statement.setString(8, event.getDetailJson());
            statement.executeUpdate();
        } catch (Exception ex) {
            throw new IllegalStateException("MySQL audit write failed", ex);
        }
    }

    public List<AuditEventEntity> recent(int limit, int offset) {
        String sql = "SELECT id, at, actor, action, entity_type, entity_id, run_id, detail_json FROM audit_events ORDER BY at DESC LIMIT ? OFFSET ?";
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, limit);
            statement.setInt(2, offset);
            return read(statement);
        } catch (Exception ex) {
            throw new IllegalStateException("MySQL audit read failed", ex);
        }
    }

    public List<AuditEventEntity> forRun(String runId) {
        String sql = "SELECT id, at, actor, action, entity_type, entity_id, run_id, detail_json FROM audit_events WHERE run_id = ? ORDER BY at ASC";
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            return read(statement);
        } catch (Exception ex) {
            throw new IllegalStateException("MySQL audit read failed", ex);
        }
    }

    private void initialize() {
        String sql = """
                CREATE TABLE IF NOT EXISTS audit_events (
                  id VARCHAR(64) PRIMARY KEY,
                  at TIMESTAMP(3) NOT NULL,
                  actor VARCHAR(64) NOT NULL,
                  action VARCHAR(128) NOT NULL,
                  entity_type VARCHAR(64) NOT NULL,
                  entity_id VARCHAR(128),
                  run_id VARCHAR(64),
                  detail_json MEDIUMTEXT
                )
                """;
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.execute();
        } catch (Exception ex) {
            throw new IllegalStateException("MySQL audit schema failed", ex);
        }
    }

    private List<AuditEventEntity> read(PreparedStatement statement) throws Exception {
        List<AuditEventEntity> events = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                AuditEventEntity event = new AuditEventEntity();
                event.setId(rs.getString("id"));
                Timestamp at = rs.getTimestamp("at");
                event.setAt(at == null ? Instant.now() : at.toInstant());
                event.setActor(rs.getString("actor"));
                event.setAction(rs.getString("action"));
                event.setEntityType(rs.getString("entity_type"));
                event.setEntityId(rs.getString("entity_id"));
                event.setRunId(rs.getString("run_id"));
                event.setDetailJson(rs.getString("detail_json"));
                events.add(event);
            }
        }
        return events;
    }

    private Connection open() throws Exception {
        return DriverManager.getConnection(url, username, password);
    }
}
