package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.config.ChainlineProperties;
import com.chainline.store.ConnectionRepository;
import com.chainline.store.ScriptRepository;
import com.chainline.store.WorkflowRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class WorkflowValidator {
    private static final Pattern TEMPLATE = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*}}");
    private static final Set<String> CONNECTOR_TYPES = Set.of(
            "rest", "graphql", "soap", "mysql", "sqlserver", "snowflake", "oracle", "h2", "database",
            "ad", "jndi", "ldap", "script", "file", "sftp", "storage", "blob", "s3",
            "paginate", "poll");
    private static final Set<String> CONTROL_TYPES = Set.of(
            "if", "switch", "serial", "parallel", "foreach", "workflow", "map", "try",
            "delay", "while", "wait", "filter", "flatten", "groupby", "aggregate", "chunk",
            "transaction", "set", "assign", "variables", "transform");
    private static final Set<String> NESTED = Set.of(
            "steps", "then", "else", "default", "try", "catch", "finally", "compensate");

    private final ObjectMapper mapper;
    private final ConnectionRepository connections;
    private final ScriptRepository scripts;
    private final WorkflowRepository workflows;
    private final ChainlineProperties properties;

    public WorkflowValidator(
            ObjectMapper mapper,
            ConnectionRepository connections,
            ScriptRepository scripts,
            WorkflowRepository workflows,
            ChainlineProperties properties) {
        this.mapper = mapper;
        this.connections = connections;
        this.scripts = scripts;
        this.workflows = workflows;
        this.properties = properties;
    }

    public ObjectNode validate(JsonNode definition, boolean checkReferences) {
        ArrayNode errors = mapper.createArrayNode();
        if (definition == null || !definition.isObject()) {
            add(errors, null, "definition", "workflow definition must be an object");
            return result(errors);
        }
        JsonNode steps = definition.path("steps");
        if (!steps.isArray() || steps.isEmpty()) {
            add(errors, null, "steps", "workflow definition requires a non-empty steps array");
            return result(errors);
        }
        int declared = countSteps(steps) + countSteps(definition.path("compensate"));
        if (declared > properties.getMaxSteps()) {
            add(errors, null, "steps", "Workflow exceeds max steps");
        }
        if (definition.path("trigger").has("schedule")) {
            add(errors, null, "trigger.schedule", "Remove trigger.schedule. A run starts from the API or a webhook");
        }
        Set<String> ids = new HashSet<>();
        collectIds(steps, ids);
        collectIds(definition.path("compensate"), ids);
        Set<String> seen = new HashSet<>();
        walk(steps, ids, seen, errors, checkReferences, false);
        if (definition.has("compensate")) {
            walk(definition.get("compensate"), ids, seen, errors, checkReferences, false);
        }
        return result(errors);
    }

    public void requireValid(JsonNode definition, boolean checkReferences) {
        ObjectNode report = validate(definition, checkReferences);
        if (!report.path("valid").asBoolean(false)) {
            throw new ApiException(400, "WORKFLOW_INVALID", "Workflow definition is invalid", false, report);
        }
    }

    public String stepType(JsonNode step) {
        if (step.has("forEach") || "foreach".equalsIgnoreCase(step.path("type").asText(""))) {
            return "foreach";
        }
        String type = step.path("type").asText("").toLowerCase(Locale.ROOT);
        if ("if".equals(type) || "ifelse".equals(type) || "if-else".equals(type)
                || step.has("then") || step.has("else") || (step.has("if") && !step.has("connectionId"))) {
            return "if";
        }
        if ("switch".equals(type) || step.has("cases") || (step.has("switch") && !step.has("connectionId"))) {
            return "switch";
        }
        if ("serial".equals(type) || "sequence".equals(type) || "sequential".equals(type)) {
            return "serial";
        }
        if ("try".equals(type) || "trycatch".equals(type) || step.has("catch") || step.has("finally")) {
            return "try";
        }
        if ("delay".equals(type) || "waitms".equals(type)) {
            return "delay";
        }
        if ("set".equals(type) || "assign".equals(type) || "variables".equals(type)) {
            return "set";
        }
        if ("while".equals(type) || step.has("while")) {
            return "while";
        }
        if ("wait".equals(type) || "callback".equals(type)) {
            return "wait";
        }
        if ("groupby".equals(type) || "group-by".equals(type)) {
            return "groupby";
        }
        return type;
    }

    private void collectIds(JsonNode steps, Set<String> ids) {
        if (steps == null || steps.isNull() || steps.isMissingNode()) {
            return;
        }
        if (steps.isObject()) {
            String id = steps.path("id").asText(null);
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
            for (String field : NESTED) {
                collectIds(steps.path(field), ids);
            }
            JsonNode cases = steps.path("cases");
            if (cases.isArray()) {
                cases.forEach(candidate -> collectIds(candidate.path("steps"), ids));
            }
            return;
        }
        if (!steps.isArray()) {
            return;
        }
        for (JsonNode step : steps) {
            collectIds(step, ids);
        }
    }

    private void walk(
            JsonNode steps,
            Set<String> ids,
            Set<String> seen,
            ArrayNode errors,
            boolean checkReferences,
            boolean insideTransaction) {
        if (steps == null || steps.isNull() || steps.isMissingNode()) {
            return;
        }
        if (steps.isObject()) {
            walk(mapper.createArrayNode().add(steps), ids, seen, errors, checkReferences, insideTransaction);
            return;
        }
        if (!steps.isArray()) {
            return;
        }
        for (JsonNode step : steps) {
            if (!step.isObject()) {
                add(errors, null, "steps", "Each step must be an object");
                continue;
            }
            String stepId = step.path("id").asText(null);
            if (stepId == null || stepId.isBlank()) {
                add(errors, null, "id", "Each step requires an id");
                continue;
            }
            if (!seen.add(stepId)) {
                add(errors, stepId, "id", "Step id must be unique");
            }
            String type = stepType(step);
            if (type.isBlank()) {
                add(errors, stepId, "type", "Step requires a type or a recognized control shape");
            } else if (!CONNECTOR_TYPES.contains(type) && !CONTROL_TYPES.contains(type)) {
                add(errors, stepId, "type", "Unsupported step type: " + type);
            }
            boolean connector = CONNECTOR_TYPES.contains(type);
            if ((connector && !insideTransaction) || "transaction".equals(type)) {
                String connectionId = step.path("connectionId").asText(null);
                if (connectionId == null || connectionId.isBlank()) {
                    add(errors, stepId, "connectionId", "Step requires connectionId");
                } else if (checkReferences && !connections.existsById(connectionId)) {
                    add(errors, stepId, "connectionId", "Connection not found: " + connectionId);
                }
            } else if (connector && insideTransaction && checkReferences) {
                String connectionId = step.path("connectionId").asText(null);
                if (connectionId != null && !connectionId.isBlank() && !connections.existsById(connectionId)) {
                    add(errors, stepId, "connectionId", "Connection not found: " + connectionId);
                }
            }
            if ("script".equals(type)) {
                String scriptId = step.path("scriptId").asText(null);
                if (scriptId == null || scriptId.isBlank()) {
                    add(errors, stepId, "scriptId", "Script step requires scriptId");
                } else if (checkReferences && !scripts.existsById(scriptId)) {
                    add(errors, stepId, "scriptId", "Script not found: " + scriptId);
                }
            }
            if ("workflow".equals(type)) {
                String workflowId = step.path("workflowId").asText(null);
                if (workflowId == null || workflowId.isBlank()) {
                    add(errors, stepId, "workflowId", "Workflow step requires workflowId");
                } else if (checkReferences && !workflows.existsById(workflowId)) {
                    add(errors, stepId, "workflowId", "Workflow not found: " + workflowId);
                }
            }
            if ("foreach".equals(type) && !step.has("forEach")) {
                add(errors, stepId, "forEach", "forEach step requires forEach");
            }
            if ("transaction".equals(type) && (!step.path("steps").isArray() || step.path("steps").isEmpty())) {
                add(errors, stepId, "steps", "transaction step requires a non-empty steps array");
            }
            if ("set".equals(type) && !step.path("variables").isObject() && !step.path("value").isObject()) {
                add(errors, stepId, "variables", "set step requires a variables object");
            }
            checkTemplates(step, stepId, ids, errors);
            walk(step.path("steps"), ids, seen, errors, checkReferences, insideTransaction || "transaction".equals(type));
            walk(step.path("then"), ids, seen, errors, checkReferences, false);
            walk(step.path("else"), ids, seen, errors, checkReferences, false);
            walk(step.path("default"), ids, seen, errors, checkReferences, false);
            walk(step.path("try"), ids, seen, errors, checkReferences, false);
            walk(step.path("catch"), ids, seen, errors, checkReferences, false);
            walk(step.path("finally"), ids, seen, errors, checkReferences, false);
            JsonNode cases = step.path("cases");
            if (cases.isArray()) {
                for (JsonNode candidate : cases) {
                    walk(candidate.path("steps"), ids, seen, errors, checkReferences, false);
                }
            }
            if (step.path("compensate").isObject()) {
                walk(step.get("compensate"), ids, seen, errors, checkReferences, false);
            }
        }
    }

    private void checkTemplates(JsonNode step, String stepId, Set<String> ids, ArrayNode errors) {
        step.fields().forEachRemaining(entry -> {
            if (NESTED.contains(entry.getKey()) || "cases".equals(entry.getKey())) {
                return;
            }
            checkTemplateNode(entry.getValue(), stepId, ids, errors);
        });
        JsonNode cases = step.path("cases");
        if (cases.isArray()) {
            for (JsonNode candidate : cases) {
                candidate.fields().forEachRemaining(entry -> {
                    if (!"steps".equals(entry.getKey())) {
                        checkTemplateNode(entry.getValue(), stepId, ids, errors);
                    }
                });
            }
        }
    }

    private void checkTemplateNode(JsonNode node, String stepId, Set<String> ids, ArrayNode errors) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (node.isTextual()) {
            Matcher matcher = TEMPLATE.matcher(node.asText());
            while (matcher.find()) {
                String path = matcher.group(1).trim();
                if (path.startsWith("steps.")) {
                    String referenced = path.substring("steps.".length()).split("\\.")[0];
                    if (!referenced.isBlank() && !ids.contains(referenced)) {
                        add(errors, stepId, "template", "Template references unknown step: " + referenced);
                    }
                }
            }
            return;
        }
        if (node.isArray() || node.isObject()) {
            node.forEach(child -> checkTemplateNode(child, stepId, ids, errors));
        }
    }

    private int countSteps(JsonNode steps) {
        if (steps == null || steps.isNull() || steps.isMissingNode()) {
            return 0;
        }
        if (steps.isObject()) {
            return 1 + countNested(steps);
        }
        if (!steps.isArray()) {
            return 0;
        }
        int count = 0;
        for (JsonNode step : steps) {
            count++;
            count += countNested(step);
        }
        return count;
    }

    private int countNested(JsonNode step) {
        int count = 0;
        count += countSteps(step.path("steps"));
        count += countSteps(step.path("then"));
        count += countSteps(step.path("else"));
        count += countSteps(step.path("default"));
        count += countSteps(step.path("try"));
        count += countSteps(step.path("catch"));
        count += countSteps(step.path("finally"));
        JsonNode cases = step.path("cases");
        if (cases.isArray()) {
            for (JsonNode candidate : cases) {
                count += countSteps(candidate.path("steps"));
            }
        }
        return count;
    }

    private ObjectNode result(ArrayNode errors) {
        ObjectNode report = mapper.createObjectNode();
        report.put("valid", errors.isEmpty());
        report.set("errors", errors);
        return report;
    }

    private void add(ArrayNode errors, String stepId, String field, String message) {
        ObjectNode error = errors.addObject();
        if (stepId != null && !stepId.isBlank()) {
            error.put("stepId", stepId);
        }
        error.put("field", field);
        error.put("message", message);
    }
}
