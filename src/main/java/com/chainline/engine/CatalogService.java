package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.audit.AuditService;
import com.chainline.connector.FileConnector;
import com.chainline.connector.JdbcConnector;
import com.chainline.connector.JndiConnector;
import com.chainline.connector.RestConnector;
import com.chainline.connector.SftpConnector;
import com.chainline.connector.StepResult;
import com.chainline.connector.StorageConnector;
import com.chainline.domain.EnvSecrets;
import com.chainline.domain.Ids;
import com.chainline.domain.Jsons;
import com.chainline.domain.SecretRedactor;
import com.chainline.store.ConnectionEntity;
import com.chainline.store.ConnectionRepository;
import com.chainline.store.ScriptEntity;
import com.chainline.store.ScriptRepository;
import com.chainline.store.WorkflowEntity;
import com.chainline.store.WorkflowRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CatalogService {
    private static final Set<String> KINDS = Set.of(
            "rest", "mysql", "sqlserver", "snowflake", "h2", "script", "ad", "jndi", "ldap",
            "file", "sftp", "storage", "blob", "s3");
    private final ConnectionRepository connections;
    private final ScriptRepository scripts;
    private final WorkflowRepository workflows;
    private final Jsons jsons;
    private final SecretRedactor redactor;
    private final AuditService audit;
    private final RestConnector restConnector;
    private final JdbcConnector jdbcConnector;
    private final JndiConnector jndiConnector;
    private final EnvSecrets envSecrets;
    private final FileConnector fileConnector;
    private final SftpConnector sftpConnector;
    private final StorageConnector storageConnector;

    public CatalogService(
            ConnectionRepository connections,
            ScriptRepository scripts,
            WorkflowRepository workflows,
            Jsons jsons,
            SecretRedactor redactor,
            AuditService audit,
            RestConnector restConnector,
            JdbcConnector jdbcConnector,
            JndiConnector jndiConnector,
            EnvSecrets envSecrets,
            FileConnector fileConnector,
            SftpConnector sftpConnector,
            StorageConnector storageConnector) {
        this.connections = connections;
        this.scripts = scripts;
        this.workflows = workflows;
        this.jsons = jsons;
        this.redactor = redactor;
        this.audit = audit;
        this.restConnector = restConnector;
        this.jdbcConnector = jdbcConnector;
        this.jndiConnector = jndiConnector;
        this.envSecrets = envSecrets;
        this.fileConnector = fileConnector;
        this.sftpConnector = sftpConnector;
        this.storageConnector = storageConnector;
    }

    public List<ObjectNode> listConnections() {
        return connections.findAll().stream().map(this::toConnectionView).toList();
    }

    public ObjectNode getConnection(String id) {
        return toConnectionView(requireConnection(id));
    }

    public ConnectionEntity requireConnection(String id) {
        return connections.findById(id).orElseThrow(() -> new ApiException(404, "Connection not found: " + id));
    }

    @Transactional
    public ObjectNode saveConnection(JsonNode body, boolean create) {
        String id = body.path("id").asText(null);
        if (id == null || id.isBlank()) {
            id = Ids.next("con");
        }
        String kind = normalizeKind(body.path("kind").asText(""));
        if (!KINDS.contains(kind)) {
            throw new ApiException(400, "kind must be rest, mysql, sqlserver, snowflake, h2, script, ad, file, sftp, or storage");
        }
        ConnectionEntity entity = connections.findById(id).orElse(null);
        if (create && entity != null) {
            throw new ApiException(409, "Connection already exists: " + id);
        }
        Instant now = Instant.now();
        if (entity == null) {
            entity = new ConnectionEntity();
            entity.setId(id);
            entity.setCreatedAt(now);
        }
        JsonNode incoming = body.path("config");
        if (incoming.isMissingNode() || incoming.isNull()) {
            throw new ApiException(400, "config is required");
        }
        JsonNode merged = mergeSecrets(entity.getConfigJson() == null ? null : jsons.read(entity.getConfigJson()), incoming);
        entity.setName(body.path("name").asText(id));
        entity.setKind(kind);
        entity.setConfigJson(jsons.write(merged));
        entity.setUpdatedAt(now);
        connections.save(entity);
        jdbcConnector.evict(id);
        audit.record(create ? "connection.create" : "connection.update", "connection", id, null, Map.of("kind", kind));
        return toConnectionView(entity);
    }

    @Transactional
    public void deleteConnection(String id) {
        requireConnection(id);
        connections.deleteById(id);
        jdbcConnector.evict(id);
        audit.record("connection.delete", "connection", id, null, Map.of());
    }

    public ObjectNode testConnection(String id) {
        ConnectionEntity entity = requireConnection(id);
        JsonNode config = envSecrets.resolve(jsons.read(entity.getConfigJson()));
        StepResult result = switch (entity.getKind()) {
            case "rest" -> restConnector.test(config);
            case "mysql", "sqlserver", "snowflake", "h2" -> jdbcConnector.test(entity.getId(), entity.getKind(), config);
            case "ad" -> jndiConnector.test(config);
            case "script" -> StepResult.ok(jsons.toNode(Map.of("ok", true, "runtime", config.path("runtime").asText("bash"))));
            case "file" -> fileConnector.test(config);
            case "sftp" -> sftpConnector.test(config);
            case "storage", "blob", "s3" -> storageConnector.test(config);
            default -> StepResult.fail("Unsupported connection kind", null);
        };
        audit.record("connection.test", "connection", id, null, Map.of("success", result.success()));
        ObjectNode view = jsons.mapper().createObjectNode();
        view.put("success", result.success());
        view.set("output", result.output());
        if (result.error() != null) {
            view.put("error", result.error());
        }
        return view;
    }

    public List<ScriptEntity> listScripts() {
        return scripts.findAll();
    }

    public ScriptEntity requireScript(String id) {
        return scripts.findById(id).orElseThrow(() -> new ApiException(404, "Script not found: " + id));
    }

    @Transactional
    public ScriptEntity saveScript(JsonNode body, boolean create) {
        String id = body.path("id").asText(null);
        if (id == null || id.isBlank()) {
            id = Ids.next("scr");
        }
        ScriptEntity entity = scripts.findById(id).orElse(null);
        if (create && entity != null) {
            throw new ApiException(409, "Script already exists: " + id);
        }
        Instant now = Instant.now();
        if (entity == null) {
            entity = new ScriptEntity();
            entity.setId(id);
            entity.setCreatedAt(now);
        }
        String runtime = body.path("runtime").asText("bash").toLowerCase(Locale.ROOT);
        if (!Set.of("bash", "shell", "sh", "powershell", "pwsh").contains(runtime)) {
            throw new ApiException(400, "runtime must be bash or powershell");
        }
        String source = body.path("source").asText(null);
        if (source == null || source.isBlank()) {
            throw new ApiException(400, "source is required");
        }
        entity.setName(body.path("name").asText(id));
        entity.setRuntime(runtime);
        entity.setSource(source);
        entity.setTimeoutMs(body.has("timeoutMs") ? body.path("timeoutMs").asInt() : null);
        entity.setUpdatedAt(now);
        scripts.save(entity);
        audit.record(create ? "script.create" : "script.update", "script", id, null, Map.of("runtime", runtime));
        return entity;
    }

    @Transactional
    public void deleteScript(String id) {
        requireScript(id);
        scripts.deleteById(id);
        audit.record("script.delete", "script", id, null, Map.of());
    }

    public List<ObjectNode> listWorkflows() {
        return workflows.findAll().stream().map(this::toWorkflowView).toList();
    }

    public ObjectNode getWorkflow(String id) {
        return toWorkflowView(requireWorkflow(id));
    }

    public WorkflowEntity requireWorkflow(String id) {
        return workflows.findById(id).orElseThrow(() -> new ApiException(404, "Workflow not found: " + id));
    }

    @Transactional
    public ObjectNode saveWorkflow(JsonNode body, boolean create) {
        String id = body.path("id").asText(null);
        if (id == null || id.isBlank()) {
            id = Ids.next("wf");
        }
        WorkflowEntity entity = workflows.findById(id).orElse(null);
        if (create && entity != null) {
            throw new ApiException(409, "Workflow already exists: " + id);
        }
        JsonNode definition = body.has("definition") ? body.get("definition") : body;
        if (!definition.has("steps") || !definition.get("steps").isArray() || definition.get("steps").isEmpty()) {
            throw new ApiException(400, "workflow definition requires a non-empty steps array");
        }
        Instant now = Instant.now();
        if (entity == null) {
            entity = new WorkflowEntity();
            entity.setId(id);
            entity.setCreatedAt(now);
        }
        entity.setName(body.path("name").asText(definition.path("name").asText(id)));
        entity.setDescription(body.path("description").asText(definition.path("description").asText("")));
        entity.setDefinitionJson(jsons.write(definition));
        entity.setEnabled(!body.has("enabled") || body.path("enabled").asBoolean(true));
        entity.setUpdatedAt(now);
        workflows.save(entity);
        audit.record(create ? "workflow.create" : "workflow.update", "workflow", id, null, Map.of("steps", definition.get("steps").size()));
        return toWorkflowView(entity);
    }

    @Transactional
    public void deleteWorkflow(String id) {
        requireWorkflow(id);
        workflows.deleteById(id);
        audit.record("workflow.delete", "workflow", id, null, Map.of());
    }

    public ObjectNode toConnectionView(ConnectionEntity entity) {
        ObjectNode view = jsons.mapper().createObjectNode();
        view.put("id", entity.getId());
        view.put("name", entity.getName());
        view.put("kind", entity.getKind());
        view.set("config", redactor.redact(jsons.read(entity.getConfigJson())));
        view.put("createdAt", entity.getCreatedAt().toString());
        view.put("updatedAt", entity.getUpdatedAt().toString());
        return view;
    }

    public ObjectNode toWorkflowView(WorkflowEntity entity) {
        ObjectNode view = jsons.mapper().createObjectNode();
        view.put("id", entity.getId());
        view.put("name", entity.getName());
        view.put("description", entity.getDescription());
        view.put("enabled", entity.isEnabled());
        view.set("definition", redactor.redactPayload(jsons.read(entity.getDefinitionJson())));
        view.put("createdAt", entity.getCreatedAt().toString());
        view.put("updatedAt", entity.getUpdatedAt().toString());
        return view;
    }

    private JsonNode mergeSecrets(JsonNode existing, JsonNode incoming) {
        if (existing == null || !existing.isObject() || !incoming.isObject()) {
            return incoming;
        }
        ObjectNode merged = existing.deepCopy();
        incoming.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value != null && value.isObject() && merged.path(entry.getKey()).isObject()) {
                merged.set(entry.getKey(), mergeSecrets(merged.get(entry.getKey()), value));
            } else if (isBlankSecret(entry.getKey(), value) && merged.has(entry.getKey())) {
                // Keep the stored secret when the caller sends an empty placeholder.
            } else {
                merged.set(entry.getKey(), value);
            }
        });
        return merged;
    }

    private boolean isBlankSecret(String key, JsonNode value) {
        String normalized = key.toLowerCase(Locale.ROOT);
        boolean secret = normalized.contains("password")
                || normalized.contains("secret")
                || normalized.contains("token")
                || normalized.equals("value")
                || normalized.equals("privatekey");
        return secret && (value == null || value.isNull() || (value.isTextual() && value.asText().isBlank()));
    }

    private String normalizeKind(String kind) {
        String value = kind == null ? "" : kind.toLowerCase(Locale.ROOT);
        return switch (value) {
            case "jndi", "ldap", "activedirectory", "active-directory" -> "ad";
            case "mssql", "sql_server" -> "sqlserver";
            case "blob", "s3" -> "storage";
            default -> value;
        };
    }

    public List<String> connectionIds() {
        List<String> ids = new ArrayList<>();
        connections.findAll().forEach(entity -> ids.add(entity.getId()));
        return ids;
    }
}
