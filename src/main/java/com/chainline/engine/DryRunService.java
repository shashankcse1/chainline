package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.audit.AuditService;
import com.chainline.domain.Jsons;
import com.chainline.store.WorkflowEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class DryRunService {
    private final CatalogService catalog;
    private final WorkflowValidator validator;
    private final TemplateResolver templates;
    private final Jsons jsons;
    private final AuditService audit;

    public DryRunService(
            CatalogService catalog,
            WorkflowValidator validator,
            TemplateResolver templates,
            Jsons jsons,
            AuditService audit) {
        this.catalog = catalog;
        this.validator = validator;
        this.templates = templates;
        this.jsons = jsons;
        this.audit = audit;
    }

    public ObjectNode dryRun(String workflowId, JsonNode request) {
        WorkflowEntity workflow = catalog.requireWorkflow(workflowId);
        JsonNode definition = jsons.read(workflow.getDefinitionJson());
        validator.requireValid(definition, true);
        JsonNode input = request != null && request.has("input")
                ? request.get("input")
                : jsons.mapper().createObjectNode();
        String invalid = InputValidator.validate(definition.path("input"), input);
        if (invalid != null) {
            ObjectNode details = jsons.mapper().createObjectNode();
            details.put("workflowId", workflowId);
            throw new ApiException(400, "INPUT_INVALID", invalid, false, details);
        }
        ObjectNode context = jsons.mapper().createObjectNode();
        context.set("input", input);
        context.set("steps", jsons.mapper().createObjectNode());
        context.set("vars", declaredVariables(definition, context));
        ObjectNode plan = jsons.mapper().createObjectNode();
        plan.put("dryRun", true);
        plan.put("workflowId", workflowId);
        plan.put("enabled", workflow.isEnabled());
        plan.set("input", input);
        plan.set("vars", context.get("vars"));
        plan.set("steps", planSteps(definition.path("steps"), context));
        if (definition.has("compensate")) {
            plan.set("compensate", planSteps(definition.get("compensate"), context));
        }
        audit.record("workflow.dry-run", "workflow", workflowId, null, Map.of("steps", plan.path("steps").size()));
        return plan;
    }

    private ArrayNode planSteps(JsonNode steps, ObjectNode context) {
        ArrayNode planned = jsons.mapper().createArrayNode();
        if (steps == null || steps.isNull() || steps.isMissingNode()) {
            return planned;
        }
        if (steps.isObject()) {
            planned.add(planStep(steps, context));
            return planned;
        }
        if (!steps.isArray()) {
            return planned;
        }
        for (JsonNode step : steps) {
            planned.add(planStep(step, context));
        }
        return planned;
    }

    private ObjectNode planStep(JsonNode step, ObjectNode context) {
        String type = validator.stepType(step);
        String stepId = step.path("id").asText();
        ObjectNode planned = jsons.mapper().createObjectNode();
        planned.put("id", stepId);
        planned.put("type", type);
        if (step.has("when") && !"if".equals(type)) {
            JsonNode when = templates.resolvePreserving(step.get("when"), context);
            planned.set("when", when);
            if (templates.unresolved(when)) {
                planned.put("conditional", true);
            } else if (!conditionPasses(step.get("when"), context)) {
                planned.put("skipped", true);
                remember(context, stepId);
                return planned;
            }
        }
        switch (type) {
            case "if" -> planIf(step, planned, context);
            case "switch" -> planSwitch(step, planned, context);
            case "foreach" -> planForeach(step, planned, context);
            case "while" -> {
                planned.put("repeats", true);
                planned.set("steps", planSteps(step.path("steps"), context));
            }
            case "try" -> {
                planned.set("try", planSteps(step.path("try").isArray() ? step.get("try") : step.path("steps"), context));
                planned.set("catch", planSteps(step.path("catch"), context));
                planned.set("finally", planSteps(step.path("finally"), context));
            }
            case "serial", "parallel", "transaction" -> {
                if (step.has("connectionId")) {
                    planned.put("connectionId", step.path("connectionId").asText());
                }
                planned.set("steps", planSteps(step.path("steps"), context));
            }
            case "workflow" -> {
                planned.put("workflowId", step.path("workflowId").asText());
                planned.set("input", templates.resolvePreserving(step.path("input"), context));
            }
            case "transform" -> {
                JsonNode source = step.has("value") ? step.get("value") : step.get("output");
                JsonNode resolved = templates.resolvePreserving(source, context);
                if (resolved != null && !templates.unresolved(resolved) && !templates.unresolved(step)) {
                    planned.set("value", TransformSupport.apply(templates.resolve(source, context), templates.resolve(step, context), jsons.mapper()));
                } else {
                    planned.set("value", resolved);
                }
            }
            case "set" -> {
                JsonNode source = step.has("variables") ? step.get("variables") : step.get("value");
                JsonNode resolved = templates.resolvePreserving(source, context);
                planned.set("variables", resolved);
                if (resolved != null && resolved.isObject() && !templates.unresolved(resolved)) {
                    ObjectNode vars = context.has("vars") && context.get("vars").isObject()
                            ? (ObjectNode) context.get("vars")
                            : context.putObject("vars");
                    resolved.fields().forEachRemaining(entry -> vars.set(entry.getKey(), entry.getValue()));
                }
            }
            default -> planned.set("request", plannedRequest(step, context));
        }
        if (step.path("compensate").isObject()) {
            planned.set("compensate", planStep(step.get("compensate"), context));
        }
        remember(context, stepId);
        return planned;
    }

    private void planIf(JsonNode step, ObjectNode planned, ObjectNode context) {
        JsonNode when = step.has("when") ? step.get("when") : step.get("if");
        JsonNode resolved = templates.resolvePreserving(when, context);
        planned.set("if", resolved);
        if (templates.unresolved(resolved) || templates.unresolved(when)) {
            planned.put("conditional", true);
            planned.set("then", planSteps(step.path("then"), context.deepCopy()));
            planned.set("else", planSteps(step.path("else"), context.deepCopy()));
            return;
        }
        boolean matched = conditionPasses(when, context);
        planned.put("branch", matched ? "then" : "else");
        planned.set(matched ? "then" : "else", planSteps(step.path(matched ? "then" : "else"), context));
    }

    private void planSwitch(JsonNode step, ObjectNode planned, ObjectNode context) {
        JsonNode on = step.has("on") ? step.get("on") : step.get("switch");
        JsonNode resolved = on != null && on.isTextual() && !on.asText().contains("{{")
                ? templates.lookup(on.asText().trim(), context)
                : templates.resolvePreserving(on, context);
        planned.set("on", resolved == null ? jsons.mapper().nullNode() : resolved);
        JsonNode cases = step.path("cases");
        if (templates.unresolved(resolved) || (on != null && templates.unresolved(on))) {
            planned.put("conditional", true);
            ArrayNode options = planned.putArray("cases");
            if (cases.isArray()) {
                for (JsonNode candidate : cases) {
                    ObjectNode option = options.addObject();
                    if (candidate.has("equals")) {
                        option.set("equals", candidate.get("equals"));
                    }
                    option.set("steps", planSteps(candidate.path("steps"), context.deepCopy()));
                }
            }
            planned.set("default", planSteps(step.path("default"), context.deepCopy()));
            return;
        }
        JsonNode matchedSteps = null;
        String matched = "default";
        if (cases.isArray()) {
            for (int i = 0; i < cases.size(); i++) {
                JsonNode candidate = cases.get(i);
                if (switchMatches(candidate, resolved, context)) {
                    matchedSteps = candidate.path("steps");
                    matched = candidate.has("equals") ? candidate.path("equals").asText() : "case-" + i;
                    break;
                }
            }
        }
        if (matchedSteps == null) {
            matchedSteps = step.path("default");
        }
        planned.put("branch", matched);
        planned.set("steps", planSteps(matchedSteps, context));
    }

    private void planForeach(JsonNode step, ObjectNode planned, ObjectNode context) {
        JsonNode items = templates.resolvePreserving(step.get("forEach"), context);
        planned.set("forEach", items);
        if (items != null && items.isArray()) {
            planned.put("itemCount", items.size());
        } else {
            planned.put("conditional", true);
        }
        ObjectNode nested = context.deepCopy();
        String as = step.path("as").asText("item");
        if (items != null && items.isArray() && !items.isEmpty()) {
            nested.set(as, items.get(0));
            nested.set("item", items.get(0));
        } else {
            nested.put(as, "{{" + as + "}}");
        }
        planned.set("steps", planSteps(step.path("steps"), nested));
    }

    private ObjectNode plannedRequest(JsonNode step, JsonNode context) {
        ObjectNode request = jsons.mapper().createObjectNode();
        copyResolved(step, request, context, "connectionId");
        copyResolved(step, request, context, "scriptId");
        copyResolved(step, request, context, "method");
        copyResolved(step, request, context, "path");
        copyResolved(step, request, context, "url");
        copyResolved(step, request, context, "query");
        copyResolved(step, request, context, "headers");
        copyResolved(step, request, context, "body");
        copyResolved(step, request, context, "sql");
        copyResolved(step, request, context, "operation");
        copyResolved(step, request, context, "args");
        copyResolved(step, request, context, "content");
        copyResolved(step, request, context, "table");
        copyResolved(step, request, context, "filter");
        copyResolved(step, request, context, "value");
        copyResolved(step, request, context, "items");
        copyResolved(step, request, context, "delayMs");
        copyResolved(step, request, context, "delaySeconds");
        copyResolved(step, request, context, "delayMinutes");
        copyResolved(step, request, context, "delayHours");
        copyResolved(step, request, context, "delay");
        copyResolved(step, request, context, "until");
        copyResolved(step, request, context, "date");
        return request;
    }

    private ObjectNode declaredVariables(JsonNode definition, ObjectNode context) {
        ObjectNode vars = jsons.mapper().createObjectNode();
        JsonNode declared = definition.path("variables");
        if (declared.isObject()) {
            JsonNode resolved = templates.resolvePreserving(declared, context);
            if (resolved.isObject()) {
                resolved.fields().forEachRemaining(entry -> vars.set(entry.getKey(), entry.getValue()));
            }
        }
        return vars;
    }

    private void copyResolved(JsonNode step, ObjectNode request, JsonNode context, String field) {
        if (step.has(field)) {
            request.set(field, templates.resolvePreserving(step.get(field), context));
        }
    }

    private void remember(ObjectNode context, String stepId) {
        ObjectNode steps = (ObjectNode) context.get("steps");
        ObjectNode placeholder = steps.putObject(stepId);
        placeholder.put("dryRun", true);
    }

    private boolean conditionPasses(JsonNode when, JsonNode context) {
        if (when == null || when.isMissingNode() || when.isNull()) {
            return true;
        }
        if (when.isBoolean()) {
            return when.asBoolean();
        }
        JsonNode resolved = templates.resolve(when, context);
        if (resolved.has("path")) {
            JsonNode value = templates.lookup(
                    resolved.path("path").asText().replace("{{", "").replace("}}", "").trim(), context);
            if (resolved.has("equals")) {
                return value.asText("").equals(resolved.path("equals").asText());
            }
            if (resolved.has("notEquals")) {
                return !value.asText("").equals(resolved.path("notEquals").asText());
            }
            if (resolved.path("truthy").asBoolean(false)) {
                return !value.isNull() && !value.asText("").isBlank() && !"false".equalsIgnoreCase(value.asText());
            }
            if (resolved.path("exists").asBoolean(false)) {
                return value != null && !value.isNull() && !value.isMissingNode();
            }
        }
        return resolved.asBoolean(false) || (!resolved.isNull() && !resolved.asText("").isBlank());
    }

    private boolean switchMatches(JsonNode candidate, JsonNode on, JsonNode context) {
        if (candidate == null || !candidate.isObject()) {
            return false;
        }
        if (candidate.has("when") && !conditionPasses(candidate.get("when"), context)) {
            return false;
        }
        String actual = on == null || on.isNull() ? "" : on.asText();
        if (candidate.has("equals")) {
            return actual.equals(candidate.path("equals").asText());
        }
        if (candidate.has("in") && candidate.get("in").isArray()) {
            for (JsonNode option : candidate.get("in")) {
                if (actual.equals(option.asText())) {
                    return true;
                }
            }
            return false;
        }
        return candidate.has("when");
    }
}
