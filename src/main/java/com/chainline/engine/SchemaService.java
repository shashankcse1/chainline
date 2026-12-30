package com.chainline.engine;

import com.chainline.config.ChainlineProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

@Service
public class SchemaService {
    private final ObjectMapper mapper;
    private final ChainlineProperties properties;

    public SchemaService(ObjectMapper mapper, ChainlineProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    public ObjectNode schema() {
        ObjectNode root = mapper.createObjectNode();
        root.put("service", "chainline");
        root.put("authHeader", "Authorization: Bearer <key> or X-Chainline-Key: <key>");
        root.put("maxSteps", properties.getMaxSteps());
        root.set("agentLoop", agentLoop());
        root.set("errors", errors());
        root.set("redaction", redaction());
        root.set("templates", templates());
        root.set("connectionKinds", connectionKinds());
        root.set("restAuth", restAuth());
        root.set("stepTypes", stepTypes());
        root.set("runControl", runControl());
        return root;
    }

    private ArrayNode agentLoop() {
        ArrayNode loop = mapper.createArrayNode();
        loop.add("GET /api/schema");
        loop.add("Create connections, then scripts, then the workflow");
        loop.add("POST /api/workflows/validate with the definition");
        loop.add("POST /api/workflows/{id}/dry-run with the run input");
        loop.add("POST /api/workflows/{id}/runs with action start and an idempotencyKey");
        loop.add("GET /api/runs/{id} until status is succeeded, failed, paused, or cancelled");
        loop.add("POST /api/runs/{id} with action retrigger to start a new run from a succeeded run");
        loop.add("GET /api/audit/runs/{id} for the redacted trail");
        loop.add("GET /api/dashboard/daily-failures for daily failure counts and reasons");
        return loop;
    }

    private ObjectNode errors() {
        ObjectNode errors = mapper.createObjectNode();
        errors.put("shape", "{ error, code, retryable, details? }");
        ArrayNode codes = errors.putArray("codes");
        codes.add("INVALID_REQUEST");
        codes.add("WORKFLOW_INVALID");
        codes.add("INPUT_INVALID");
        codes.add("UNAUTHENTICATED");
        codes.add("NOT_FOUND");
        codes.add("CONFLICT");
        codes.add("PAYLOAD_TOO_LARGE");
        codes.add("UNAVAILABLE");
        errors.put("workflowInvalid", "details.errors is a list of { stepId, field, message }");
        return errors;
    }

    private ObjectNode redaction() {
        ObjectNode redaction = mapper.createObjectNode();
        redaction.put("reads", "Secret fields are returned empty, with <field>Set true when a value is stored");
        redaction.put("updates", "Send a blank secret to keep the stored value");
        return redaction;
    }

    private ObjectNode templates() {
        ObjectNode templates = mapper.createObjectNode();
        templates.put("input", "{{input.orderId}}");
        templates.put("step", "{{steps.fetchOrder.body.customerId}}");
        templates.put("item", "{{item.id}} or {{<as>.id}} inside forEach");
        templates.put("vars", "{{vars.orderId}}");
        templates.put("dryRun", "Unresolved tokens stay visible in a dry-run plan");
        return templates;
    }

    private ArrayNode connectionKinds() {
        ArrayNode kinds = mapper.createArrayNode();
        kinds.add(kind("rest", "baseUrl", "REST, GraphQL, and SOAP calls. Mutual TLS uses config.tls.keystore"));
        kinds.add(kind("mysql", "host, database, username", "MySQL queries and table writes"));
        kinds.add(kind("sqlserver", "host, database, username", "SQL Server queries and table writes"));
        kinds.add(kind("snowflake", "account, username", "Snowflake queries"));
        kinds.add(kind("oracle", "host, service or sid, username", "Oracle queries and table writes"));
        kinds.add(kind("h2", "jdbcUrl or host, username", "Local H2 queries"));
        kinds.add(kind("script", "runtime", "bash or powershell runtime for script steps"));
        kinds.add(kind("ad", "host, baseDn, bindDn", "Active Directory over JNDI"));
        kinds.add(kind("file", "root", "Files under the connection root"));
        kinds.add(kind("sftp", "host, username, knownHosts", "SFTP with host-key checking"));
        kinds.add(kind("storage", "bucket", "Object storage"));
        return kinds;
    }

    private ObjectNode kind(String name, String required, String purpose) {
        ObjectNode node = mapper.createObjectNode();
        node.put("kind", name);
        node.put("required", required);
        node.put("purpose", purpose);
        return node;
    }

    private ArrayNode restAuth() {
        ArrayNode auth = mapper.createArrayNode();
        for (String type : new String[] {
            "none", "basic", "bearer", "apiKey", "custom", "oauth2ClientCredentials",
            "oauth2RefreshToken", "jwtBearer", "azureAd", "azureManagedIdentity"
        }) {
            auth.add(type);
        }
        return auth;
    }

    private ArrayNode stepTypes() {
        ArrayNode types = mapper.createArrayNode();
        types.add(step("rest", "connectionId", "HTTP call. GraphQL and SOAP use the same connection"));
        types.add(step("mysql", "connectionId", "SQL or table operation"));
        types.add(step("script", "connectionId, scriptId", "Run a saved script"));
        types.add(step("ad", "connectionId", "Directory search or change"));
        types.add(step("file", "connectionId, path", "Read or write a file"));
        types.add(step("foreach", "forEach, steps", "Repeat nested steps for each item"));
        types.add(step("if", "then or else", "Branch on a condition"));
        types.add(step("switch", "cases", "Branch on a value"));
        types.add(step("parallel", "steps", "Run nested steps together"));
        types.add(step("workflow", "workflowId", "Call another workflow"));
        types.add(step("try", "try, catch", "Catch a nested failure"));
        types.add(step("wait", "id", "Pause until a callback"));
        types.add(step("transaction", "connectionId, steps", "Run database steps in one transaction"));
        types.add(step("map", "value", "Shape a value without an external call"));
        types.add(step("transform", "value", "Pick, omit, rename, or default fields on a value"));
        types.add(step("set", "variables", "Write local variables onto the run"));
        types.add(step("delay", "delayMs, delaySeconds, delayMinutes, delayHours, delay, or until", "Wait for a duration or until a date"));
        return types;
    }

    private ObjectNode step(String type, String required, String purpose) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", type);
        node.put("required", required);
        node.put("purpose", purpose);
        return node;
    }

    private ObjectNode runControl() {
        ObjectNode control = mapper.createObjectNode();
        control.put("start", "POST /api/workflows/{id}/runs { action, input, idempotencyKey, async, dryRun }");
        control.put("retrigger", "POST /api/runs/{id} { action: retrigger } starts a new run from a succeeded run");
        control.put("webhook", "POST /api/hooks/{workflowId}");
        control.put("validate", "POST /api/workflows/validate or POST /api/workflows/{id}/validate");
        control.put("dryRun", "POST /api/workflows/{id}/dry-run");
        control.put("list", "GET /api/runs?workflowId=&status=");
        control.put("statuses", "running, paused, failed, succeeded, cancelled");
        return control;
    }
}
