package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.audit.AuditService;
import com.chainline.config.ChainlineProperties;
import com.chainline.connector.JdbcConnector;
import com.chainline.connector.JndiConnector;
import com.chainline.connector.RestConnector;
import com.chainline.connector.ScriptConnector;
import com.chainline.connector.StepResult;
import com.chainline.domain.Ids;
import com.chainline.domain.Jsons;
import com.chainline.domain.SecretRedactor;
import com.chainline.store.ConnectionEntity;
import com.chainline.store.RunEntity;
import com.chainline.store.RunRepository;
import com.chainline.store.RunStepEntity;
import com.chainline.store.RunStepRepository;
import com.chainline.store.ScriptEntity;
import com.chainline.store.WorkflowEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.stereotype.Service;

@Service
public class ChainEngine {
    private static final Set<String> DB_KINDS = Set.of("mysql", "sqlserver", "snowflake", "database");
    private static final Set<String> JNDI_KINDS = Set.of("ad", "jndi", "ldap");
    private final CatalogService catalog;
    private final RunRepository runs;
    private final RunStepRepository runSteps;
    private final Jsons jsons;
    private final TemplateResolver templates;
    private final RestConnector restConnector;
    private final JdbcConnector jdbcConnector;
    private final JndiConnector jndiConnector;
    private final ScriptConnector scriptConnector;
    private final CircuitBreaker circuitBreaker;
    private final AuditService audit;
    private final SecretRedactor redactor;
    private final ChainlineProperties properties;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Set<String> activeRuns = ConcurrentHashMap.newKeySet();

    public ChainEngine(
            CatalogService catalog,
            RunRepository runs,
            RunStepRepository runSteps,
            Jsons jsons,
            TemplateResolver templates,
            RestConnector restConnector,
            JdbcConnector jdbcConnector,
            JndiConnector jndiConnector,
            ScriptConnector scriptConnector,
            CircuitBreaker circuitBreaker,
            AuditService audit,
            SecretRedactor redactor,
            ChainlineProperties properties) {
        this.catalog = catalog;
        this.runs = runs;
        this.runSteps = runSteps;
        this.jsons = jsons;
        this.templates = templates;
        this.restConnector = restConnector;
        this.jdbcConnector = jdbcConnector;
        this.jndiConnector = jndiConnector;
        this.scriptConnector = scriptConnector;
        this.circuitBreaker = circuitBreaker;
        this.audit = audit;
        this.redactor = redactor;
        this.properties = properties;
    }

    public ObjectNode handleWorkflowRun(String workflowId, JsonNode request) {
        String action = request.path("action").asText("start").toLowerCase(Locale.ROOT);
        return switch (action) {
            case "start" -> start(workflowId, request);
            case "pause", "resume" -> {
                String runId = request.path("runId").asText(null);
                if (runId == null || runId.isBlank()) {
                    throw new ApiException(400, "runId is required in the body for " + action);
                }
                yield control(request);
            }
            default -> throw new ApiException(400, "action must be start, pause, or resume");
        };
    }

    public ObjectNode control(JsonNode request) {
        String action = request.path("action").asText("").toLowerCase(Locale.ROOT);
        String runId = request.path("runId").asText(null);
        if (runId == null || runId.isBlank()) {
            throw new ApiException(400, "runId is required in the body");
        }
        return switch (action) {
            case "pause" -> pause(runId);
            case "resume" -> resume(runId, request);
            default -> throw new ApiException(400, "action must be pause or resume");
        };
    }

    public ObjectNode start(String workflowId, JsonNode request) {
        WorkflowEntity workflow = catalog.requireWorkflow(workflowId);
        if (!workflow.isEnabled()) {
            throw new ApiException(409, "Workflow is disabled");
        }
        String idempotencyKey = request.path("idempotencyKey").asText(null);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            var existing = runs.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                return toRunView(existing.get());
            }
        }
        JsonNode input = request.has("input") ? request.get("input") : jsons.mapper().createObjectNode();
        RunEntity run = new RunEntity();
        run.setId(Ids.next("run"));
        run.setWorkflowId(workflowId);
        run.setStatus("running");
        run.setInputJson(jsons.write(input));
        run.setContextJson(jsons.write(Map.of("input", input, "steps", Map.of())));
        run.setAttempt(1);
        run.setPauseRequested(false);
        run.setIdempotencyKey(idempotencyKey == null || idempotencyKey.isBlank() ? null : idempotencyKey);
        run.setStartedAt(Instant.now());
        runs.save(run);
        ObjectNode startDetail = jsons.mapper().createObjectNode();
        startDetail.put("workflowId", workflowId);
        startDetail.set("input", input);
        audit.record("run.start", "run", run.getId(), run.getId(), startDetail);
        return launch(run, workflow, false, request.path("async").asBoolean(false));
    }

    public ObjectNode pause(String runId) {
        RunEntity run = requireRun(runId);
        if ("succeeded".equals(run.getStatus()) || "paused".equals(run.getStatus())) {
            throw new ApiException(409, "Run cannot be paused from status " + run.getStatus());
        }
        if ("failed".equals(run.getStatus())) {
            throw new ApiException(409, "Failed runs stay checkpointed; resume them from the body");
        }
        run.setPauseRequested(true);
        if (!activeRuns.contains(runId)) {
            run.setStatus("paused");
            run.setFinishedAt(null);
        }
        runs.save(run);
        audit.record("run.pause", "run", run.getId(), run.getId(), Map.of("currentStepId", String.valueOf(run.getCurrentStepId())));
        return toRunView(requireRun(runId));
    }

    public ObjectNode resume(String runId, JsonNode request) {
        RunEntity run = requireRun(runId);
        if (!"failed".equals(run.getStatus()) && !"paused".equals(run.getStatus())) {
            throw new ApiException(409, "Only failed or paused runs can be resumed");
        }
        if (activeRuns.contains(runId)) {
            throw new ApiException(409, "Run is still stopping; retry resume after it pauses");
        }
        WorkflowEntity workflow = catalog.requireWorkflow(run.getWorkflowId());
        run.setStatus("running");
        run.setPauseRequested(false);
        run.setAttempt(run.getAttempt() + 1);
        run.setError(null);
        run.setFinishedAt(null);
        runs.save(run);
        audit.record("run.resume", "run", run.getId(), run.getId(), Map.of(
                "failedStepId", String.valueOf(run.getFailedStepId()),
                "currentStepId", String.valueOf(run.getCurrentStepId())));
        boolean async = request != null && request.path("async").asBoolean(false);
        return launch(run, workflow, true, async);
    }

    private ObjectNode launch(RunEntity run, WorkflowEntity workflow, boolean resume, boolean async) {
        if (async) {
            executor.submit(() -> executeSafely(run.getId(), workflow.getId(), resume));
            return toRunView(requireRun(run.getId()));
        }
        executeSafely(run.getId(), workflow.getId(), resume);
        return toRunView(requireRun(run.getId()));
    }

    private void executeSafely(String runId, String workflowId, boolean resume) {
        if (!activeRuns.add(runId)) {
            return;
        }
        try {
            execute(requireRun(runId), catalog.requireWorkflow(workflowId), resume);
        } finally {
            activeRuns.remove(runId);
        }
    }

    private RunEntity requireRun(String runId) {
        return runs.findById(runId).orElseThrow(() -> new ApiException(404, "Run not found: " + runId));
    }

    public ObjectNode getRun(String runId) {
        return toRunView(runs.findById(runId).orElseThrow(() -> new ApiException(404, "Run not found: " + runId)));
    }

    public java.util.List<ObjectNode> listRuns() {
        return runs.findTop100ByOrderByStartedAtDesc().stream().map(this::toRunView).toList();
    }

    private void execute(RunEntity run, WorkflowEntity workflow, boolean resume) {
        JsonNode definition = jsons.read(workflow.getDefinitionJson());
        JsonNode steps = definition.path("steps");
        if (steps.size() > properties.getMaxSteps()) {
            failRun(run, null, "Workflow exceeds max steps");
            return;
        }
        ObjectNode context = (ObjectNode) jsons.read(run.getContextJson());
        if (!context.has("steps")) {
            context.set("steps", jsons.mapper().createObjectNode());
        }
        ObjectNode stepOutputs = (ObjectNode) context.get("steps");

        for (JsonNode step : steps) {
            String stepId = step.path("id").asText(null);
            if (stepId == null || stepId.isBlank()) {
                failRun(run, null, "Each step requires an id");
                return;
            }
            RunStepEntity existing = runSteps.findByRunIdAndStepId(run.getId(), stepId).orElse(null);
            if (existing != null && ("succeeded".equals(existing.getStatus()) || "skipped".equals(existing.getStatus()))) {
                if (existing.getOutputJson() != null) {
                    stepOutputs.set(stepId, jsons.read(existing.getOutputJson()));
                }
                continue;
            }
            if (resume && existing != null && "succeeded".equals(existing.getStatus())) {
                continue;
            }

            run = requireRun(run.getId());
            if (run.isPauseRequested()) {
                pauseRun(run, stepId, context);
                return;
            }

            run.setCurrentStepId(stepId);
            saveRun(run);

            if (isForEach(step)) {
                if (!conditionPasses(step.path("when"), context)) {
                    saveStep(run.getId(), stepId, "skipped", 0, step, jsons.mapper().createObjectNode(), null, Instant.now(), Instant.now());
                    audit.record("step.skip", "step", stepId, run.getId(), stepDetail(step, jsons.mapper().createObjectNode(), null, 0));
                    continue;
                }
                if (!runForEach(run, workflow, definition, step, context, stepOutputs)) {
                    return;
                }
                run = requireRun(run.getId());
                continue;
            }

            JsonNode resolvedStep = templates.resolve(step, context);
            if (!conditionPasses(resolvedStep.path("when"), context)) {
                saveStep(run.getId(), stepId, "skipped", 0, resolvedStep, jsons.mapper().createObjectNode(), null, Instant.now(), Instant.now());
                audit.record("step.skip", "step", stepId, run.getId(), stepDetail(resolvedStep, jsons.mapper().createObjectNode(), null, 0));
                continue;
            }

            audit.record("step.start", "step", stepId, run.getId(), stepDetail(resolvedStep, null, null, 0));

            JsonNode resilience = mergeResilience(definition.path("resilience"), resolvedStep.path("resilience"));
            int maxAttempts = resilience.path("maxAttempts").asInt(properties.getDefaultMaxAttempts());
            int backoffMs = resilience.path("backoffMs").asInt(properties.getDefaultBackoffMs());
            double multiplier = resilience.path("backoffMultiplier").asDouble(properties.getDefaultBackoffMultiplier());
            String connectionId = resolvedStep.path("connectionId").asText(null);

            StepResult last = StepResult.fail("Step did not run", null);
            Instant started = Instant.now();
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                try {
                    if (connectionId != null) {
                        circuitBreaker.beforeCall(connectionId);
                    }
                    last = invoke(resolvedStep, context);
                    boolean transportOk = last.success();
                    if (transportOk) {
                        if (connectionId != null) {
                            circuitBreaker.onSuccess(connectionId);
                        }
                        last = EmptyResultGuard.apply(resolvedStep, last, templates);
                    }
                    if (last.success()) {
                        Instant finished = Instant.now();
                        saveStep(run.getId(), stepId, "succeeded", attempt, resolvedStep, last.output(), null, started, finished);
                        stepOutputs.set(stepId, last.output() == null ? jsons.mapper().nullNode() : last.output());
                        context.set("steps", stepOutputs);
                        run.setContextJson(jsons.write(context));
                        run.setFailedStepId(null);
                        saveRun(run);
                        audit.record("step.succeed", "step", stepId, run.getId(), stepDetail(resolvedStep, last.output(), null, attempt));
                        break;
                    }
                    if (connectionId != null && !transportOk) {
                        circuitBreaker.onFailure(connectionId);
                    }
                } catch (ApiException ex) {
                    last = StepResult.fail(ex.getMessage(), null);
                    if (connectionId != null) {
                        circuitBreaker.onFailure(connectionId);
                    }
                } catch (Exception ex) {
                    last = StepResult.fail(ex.getMessage(), null);
                    if (connectionId != null) {
                        circuitBreaker.onFailure(connectionId);
                    }
                }
                audit.record("step.retry", "step", stepId, run.getId(), stepDetail(resolvedStep, last.output(), last.error(), attempt));
                if (attempt < maxAttempts) {
                    sleep(Math.round(backoffMs * Math.pow(multiplier, attempt - 1)));
                }
            }

            if (!last.success()) {
                Instant finished = Instant.now();
                saveStep(run.getId(), stepId, "failed", maxAttempts, resolvedStep, last.output(), last.error(), started, finished);
                if (resolvedStep.path("continueOnError").asBoolean(false)) {
                    stepOutputs.set(stepId, last.output() == null ? jsons.mapper().nullNode() : last.output());
                    context.set("steps", stepOutputs);
                    run.setContextJson(jsons.write(context));
                    saveRun(run);
                    audit.record("step.continue", "step", stepId, run.getId(), stepDetail(resolvedStep, last.output(), last.error(), maxAttempts));
                    continue;
                }
                audit.record("step.fail", "step", stepId, run.getId(), stepDetail(resolvedStep, last.output(), last.error(), maxAttempts));
                failRun(run, stepId, last.error());
                return;
            }
        }

        run.setStatus("succeeded");
        run.setCurrentStepId(null);
        run.setFailedStepId(null);
        run.setFinishedAt(Instant.now());
        run.setContextJson(jsons.write(context));
        saveRun(run);
        ObjectNode succeedDetail = jsons.mapper().createObjectNode();
        succeedDetail.set("output", context);
        audit.record("run.succeed", "run", run.getId(), run.getId(), succeedDetail);
    }

    private boolean failOnEmpty(JsonNode step) {
        JsonNode rule = step.get("failOnEmpty");
        return rule != null && !rule.isNull() && !rule.isMissingNode() && !(rule.isBoolean() && !rule.asBoolean());
    }

    private void clearForEachLocals(ObjectNode context, String alias, JsonNode innerSteps, ObjectNode stepOutputs) {
        context.remove(alias);
        context.remove("item");
        context.remove("index");
        innerSteps.forEach(inner -> {
            String innerId = inner.path("id").asText(null);
            if (innerId != null && !innerId.isBlank()) {
                stepOutputs.remove(innerId);
            }
        });
        context.set("steps", stepOutputs);
    }

    private boolean isForEach(JsonNode step) {
        return step.has("forEach") || "foreach".equalsIgnoreCase(step.path("type").asText(""));
    }

    private boolean runForEach(
            RunEntity run,
            WorkflowEntity workflow,
            JsonNode definition,
            JsonNode step,
            ObjectNode context,
            ObjectNode stepOutputs) {
        String stepId = step.path("id").asText();
        JsonNode innerSteps = step.path("steps");
        if (!innerSteps.isArray() || innerSteps.isEmpty()) {
            failRun(run, stepId, "forEach requires a non-empty steps array");
            return false;
        }
        JsonNode source = step.has("forEach") ? step.get("forEach") : step.get("items");
        JsonNode items = templates.resolve(source, context);
        if (items == null || !items.isArray()) {
            failRun(run, stepId, "forEach source must resolve to an array");
            return false;
        }
        if (items.size() * innerSteps.size() > properties.getMaxSteps()) {
            failRun(run, stepId, "forEach exceeds max steps");
            return false;
        }

        ObjectNode foreachStep = step.deepCopy();
        foreachStep.set("forEach", items);
        if (failOnEmpty(step) && items.isEmpty()) {
            Instant now = Instant.now();
            saveStep(run.getId(), stepId, "failed", 1, foreachStep, items, "Empty result at forEach", now, now);
            audit.record("step.fail", "step", stepId, run.getId(), stepDetail(foreachStep, items, "Empty result at forEach", 1));
            failRun(run, stepId, "Empty result at forEach");
            return false;
        }

        String alias = step.path("as").asText("item");
        ObjectNode output = existingForEachOutput(run.getId(), stepId, items.size());
        ArrayNode results = (ArrayNode) output.get("results");
        int startIndex = output.path("completed").asInt(0);
        Instant started = Instant.now();
        audit.record("step.start", "step", stepId, run.getId(), stepDetail(foreachStep, null, null, 0));

        for (int index = startIndex; index < items.size(); index++) {
            run = requireRun(run.getId());
            if (run.isPauseRequested()) {
                context.remove(alias);
                context.remove("item");
                context.remove("index");
                saveStep(run.getId(), stepId, "running", 1, foreachStep, output, null, started, Instant.now());
                stepOutputs.set(stepId, output);
                context.set("steps", stepOutputs);
                clearForEachLocals(context, alias, innerSteps, stepOutputs);
                pauseRun(run, stepId, context);
                return false;
            }

            JsonNode item = items.get(index);
            context.set("item", item);
            context.put("index", index);
            context.set(alias, item);
            ObjectNode iteration = results.size() > index && results.get(index).isObject()
                    ? (ObjectNode) results.get(index)
                    : jsons.mapper().createObjectNode();
            iteration.put("index", index);
            iteration.set("item", item);
            ObjectNode iterationSteps = iteration.has("steps") && iteration.get("steps").isObject()
                    ? (ObjectNode) iteration.get("steps")
                    : iteration.putObject("steps");

            for (JsonNode inner : innerSteps) {
                String innerId = inner.path("id").asText(null);
                if (innerId == null || innerId.isBlank()) {
                    failRun(run, stepId, "Each forEach step requires an id");
                    return false;
                }
                String storedId = stepId + "[" + index + "]." + innerId;
                RunStepEntity existing = runSteps.findByRunIdAndStepId(run.getId(), storedId).orElse(null);
                if (existing != null && ("succeeded".equals(existing.getStatus()) || "skipped".equals(existing.getStatus()))) {
                    if (existing.getOutputJson() != null) {
                        JsonNode innerOutput = jsons.read(existing.getOutputJson());
                        iterationSteps.set(innerId, innerOutput);
                        stepOutputs.set(innerId, innerOutput);
                    }
                    continue;
                }

                run = requireRun(run.getId());
                if (run.isPauseRequested()) {
                    saveIteration(results, index, iteration);
                    output.put("completed", index);
                    output.put("count", items.size());
                    saveStep(run.getId(), stepId, "running", 1, foreachStep, output, null, started, Instant.now());
                    stepOutputs.set(stepId, output);
                    context.set("steps", stepOutputs);
                    clearForEachLocals(context, alias, innerSteps, stepOutputs);
                    pauseRun(run, stepId, context);
                    return false;
                }

                JsonNode resolvedInner = templates.resolve(inner, context);
                if (!conditionPasses(resolvedInner.path("when"), context)) {
                    Instant now = Instant.now();
                    saveStep(run.getId(), storedId, "skipped", 0, resolvedInner, jsons.mapper().createObjectNode(), null, now, now);
                    audit.record("step.skip", "step", storedId, run.getId(), stepDetail(resolvedInner, jsons.mapper().createObjectNode(), null, 0));
                    continue;
                }

                StepResult last = runResolvedStep(run, definition, resolvedInner, context, storedId);
                if (!last.success()) {
                    saveIteration(results, index, iteration);
                    output.put("completed", index);
                    output.put("count", items.size());
                    Instant finished = Instant.now();
                    saveStep(run.getId(), stepId, "failed", 1, foreachStep, output, last.error(), started, finished);
                    stepOutputs.set(stepId, output);
                    context.set("steps", stepOutputs);
                    run.setContextJson(jsons.write(context));
                    audit.record("step.fail", "step", stepId, run.getId(), stepDetail(foreachStep, output, last.error(), 1));
                    clearForEachLocals(context, alias, innerSteps, stepOutputs);
                    failRun(run, stepId, last.error());
                    return false;
                }
                iterationSteps.set(innerId, last.output() == null ? jsons.mapper().nullNode() : last.output());
                stepOutputs.set(innerId, last.output() == null ? jsons.mapper().nullNode() : last.output());
                context.set("steps", stepOutputs);
            }

            saveIteration(results, index, iteration);
            output.put("completed", index + 1);
            output.put("count", items.size());
            saveStep(run.getId(), stepId, "running", 1, foreachStep, output, null, started, Instant.now());
            stepOutputs.set(stepId, output);
            context.set("steps", stepOutputs);
            run.setContextJson(jsons.write(context));
            saveRun(run);
        }

        clearForEachLocals(context, alias, innerSteps, stepOutputs);
        Instant finished = Instant.now();
        saveStep(run.getId(), stepId, "succeeded", 1, foreachStep, output, null, started, finished);
        stepOutputs.set(stepId, output);
        context.set("steps", stepOutputs);
        run.setContextJson(jsons.write(context));
        run.setFailedStepId(null);
        saveRun(run);
        audit.record("step.succeed", "step", stepId, run.getId(), stepDetail(foreachStep, output, null, 1));
        return true;
    }

    private ObjectNode existingForEachOutput(String runId, String stepId, int count) {
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("count", count);
        output.put("completed", 0);
        output.putArray("results");
        RunStepEntity existing = runSteps.findByRunIdAndStepId(runId, stepId).orElse(null);
        if (existing == null || existing.getOutputJson() == null) {
            return output;
        }
        JsonNode previous = jsons.read(existing.getOutputJson());
        if (previous != null && previous.isObject() && previous.path("results").isArray()) {
            output.set("results", previous.get("results").deepCopy());
            output.put("completed", previous.path("completed").asInt(0));
        }
        return output;
    }

    private void saveIteration(ArrayNode results, int index, ObjectNode iteration) {
        if (results.size() > index) {
            results.set(index, iteration);
            return;
        }
        while (results.size() < index) {
            results.addObject();
        }
        results.add(iteration);
    }

    private StepResult runResolvedStep(RunEntity run, JsonNode definition, JsonNode resolvedStep, ObjectNode context, String storedId) {
        audit.record("step.start", "step", storedId, run.getId(), stepDetail(resolvedStep, null, null, 0));
        JsonNode resilience = mergeResilience(definition.path("resilience"), resolvedStep.path("resilience"));
        int maxAttempts = resilience.path("maxAttempts").asInt(properties.getDefaultMaxAttempts());
        int backoffMs = resilience.path("backoffMs").asInt(properties.getDefaultBackoffMs());
        double multiplier = resilience.path("backoffMultiplier").asDouble(properties.getDefaultBackoffMultiplier());
        String connectionId = resolvedStep.path("connectionId").asText(null);
        StepResult last = StepResult.fail("Step did not run", null);
        Instant started = Instant.now();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                if (connectionId != null) {
                    circuitBreaker.beforeCall(connectionId);
                }
                last = invoke(resolvedStep, context);
                boolean transportOk = last.success();
                if (transportOk) {
                    if (connectionId != null) {
                        circuitBreaker.onSuccess(connectionId);
                    }
                    last = EmptyResultGuard.apply(resolvedStep, last, templates);
                }
                if (last.success()) {
                    Instant finished = Instant.now();
                    saveStep(run.getId(), storedId, "succeeded", attempt, resolvedStep, last.output(), null, started, finished);
                    audit.record("step.succeed", "step", storedId, run.getId(), stepDetail(resolvedStep, last.output(), null, attempt));
                    return last;
                }
                if (connectionId != null && !transportOk) {
                    circuitBreaker.onFailure(connectionId);
                }
            } catch (ApiException ex) {
                last = StepResult.fail(ex.getMessage(), null);
                if (connectionId != null) {
                    circuitBreaker.onFailure(connectionId);
                }
            } catch (Exception ex) {
                last = StepResult.fail(ex.getMessage(), null);
                if (connectionId != null) {
                    circuitBreaker.onFailure(connectionId);
                }
            }
            audit.record("step.retry", "step", storedId, run.getId(), stepDetail(resolvedStep, last.output(), last.error(), attempt));
            if (attempt < maxAttempts) {
                sleep(Math.round(backoffMs * Math.pow(multiplier, attempt - 1)));
            }
        }
        Instant finished = Instant.now();
        saveStep(run.getId(), storedId, "failed", maxAttempts, resolvedStep, last.output(), last.error(), started, finished);
        if (resolvedStep.path("continueOnError").asBoolean(false)) {
            audit.record("step.continue", "step", storedId, run.getId(), stepDetail(resolvedStep, last.output(), last.error(), maxAttempts));
            return StepResult.ok(last.output() == null ? jsons.mapper().nullNode() : last.output());
        }
        audit.record("step.fail", "step", storedId, run.getId(), stepDetail(resolvedStep, last.output(), last.error(), maxAttempts));
        return last;
    }

    private StepResult invoke(JsonNode step, JsonNode context) {
        String type = step.path("type").asText("").toLowerCase(Locale.ROOT);
        String connectionId = step.path("connectionId").asText(null);
        if (connectionId == null) {
            return StepResult.fail("Step requires connectionId", null);
        }
        ConnectionEntity connection = catalog.requireConnection(connectionId);
        JsonNode config = jsons.read(connection.getConfigJson());
        if ("rest".equals(type) || ("rest".equals(connection.getKind()) && type.isBlank())) {
            if (!"rest".equals(connection.getKind())) {
                return StepResult.fail("REST step requires a rest connection", null);
            }
            return restConnector.execute(config, step);
        }
        if (DB_KINDS.contains(type) || DB_KINDS.contains(connection.getKind())) {
            if (!Set.of("mysql", "sqlserver", "snowflake").contains(connection.getKind())) {
                return StepResult.fail("Database step requires a mysql, sqlserver, or snowflake connection", null);
            }
            if (!type.isBlank() && !"database".equals(type) && !type.equals(connection.getKind())) {
                return StepResult.fail("Step type " + type + " does not match connection kind " + connection.getKind(), null);
            }
            return jdbcConnector.execute(connection.getKind(), config, step);
        }
        if (JNDI_KINDS.contains(type) || "ad".equals(connection.getKind())) {
            if (!"ad".equals(connection.getKind())) {
                return StepResult.fail("JNDI step requires an ad connection", null);
            }
            return jndiConnector.execute(config, step);
        }
        if ("script".equals(type) || "script".equals(connection.getKind())) {
            String scriptId = step.path("scriptId").asText(config.path("scriptId").asText(null));
            if (scriptId == null) {
                return StepResult.fail("Script step requires scriptId", null);
            }
            ScriptEntity script = catalog.requireScript(scriptId);
            ObjectNode envelope = jsons.mapper().createObjectNode();
            envelope.set("input", context.path("input"));
            envelope.set("args", step.path("args"));
            envelope.set("steps", context.path("steps"));
            Integer timeout = step.has("timeoutMs") ? step.path("timeoutMs").asInt() : null;
            return scriptConnector.execute(script, envelope, timeout);
        }
        return StepResult.fail("Unsupported step type: " + type, null);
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
            JsonNode value = templates.lookup(resolved.path("path").asText().replace("{{", "").replace("}}", "").trim(), context);
            if (resolved.has("equals")) {
                return value.asText("").equals(resolved.path("equals").asText());
            }
            if (resolved.path("truthy").asBoolean(false)) {
                return !value.isNull() && !value.asText("").isBlank() && !"false".equalsIgnoreCase(value.asText());
            }
        }
        return resolved.asBoolean(false) || (!resolved.isNull() && !resolved.asText("").isBlank());
    }

    private JsonNode mergeResilience(JsonNode workflow, JsonNode step) {
        ObjectNode merged = jsons.mapper().createObjectNode();
        if (workflow != null && workflow.isObject()) {
            merged.setAll((ObjectNode) workflow);
        }
        if (step != null && step.isObject()) {
            merged.setAll((ObjectNode) step);
        }
        return merged;
    }

    private void saveStep(
            String runId,
            String stepId,
            String status,
            int attempt,
            JsonNode input,
            JsonNode output,
            String error,
            Instant started,
            Instant finished) {
        RunStepEntity entity = runSteps.findByRunIdAndStepId(runId, stepId).orElseGet(RunStepEntity::new);
        if (entity.getId() == null) {
            entity.setId(Ids.next("stp"));
            entity.setRunId(runId);
            entity.setStepId(stepId);
        }
        entity.setStatus(status);
        entity.setAttempt(attempt);
        entity.setInputJson(input == null ? null : jsons.write(input));
        entity.setOutputJson(output == null ? null : jsons.write(output));
        entity.setError(error);
        entity.setStartedAt(started);
        entity.setFinishedAt(finished);
        entity.setDurationMs(finished.toEpochMilli() - started.toEpochMilli());
        runSteps.save(entity);
    }

    private void pauseRun(RunEntity run, String stepId, ObjectNode context) {
        run.setStatus("paused");
        run.setPauseRequested(false);
        run.setCurrentStepId(stepId);
        run.setContextJson(jsons.write(context));
        run.setFinishedAt(null);
        runs.save(run);
        audit.record("run.paused", "run", run.getId(), run.getId(), Map.of("stepId", String.valueOf(stepId)));
    }

    private void saveRun(RunEntity run) {
        RunEntity latest = runs.findById(run.getId()).orElse(run);
        run.setPauseRequested(latest.isPauseRequested());
        runs.save(run);
    }

    private void failRun(RunEntity run, String stepId, String error) {
        run.setStatus("failed");
        run.setFailedStepId(stepId);
        run.setError(error);
        run.setFinishedAt(Instant.now());
        saveRun(run);
        audit.record("run.fail", "run", run.getId(), run.getId(), Map.of("stepId", String.valueOf(stepId), "error", String.valueOf(error)));
    }

    public ObjectNode toRunView(RunEntity run) {
        ObjectNode view = jsons.mapper().createObjectNode();
        view.put("id", run.getId());
        view.put("workflowId", run.getWorkflowId());
        view.put("status", run.getStatus());
        view.set("input", redactor.redactPayload(jsons.read(run.getInputJson())));
        view.set("context", redactor.redactPayload(jsons.read(run.getContextJson())));
        view.put("currentStepId", run.getCurrentStepId());
        view.put("failedStepId", run.getFailedStepId());
        view.put("attempt", run.getAttempt());
        view.put("pauseRequested", run.isPauseRequested());
        view.put("idempotencyKey", run.getIdempotencyKey());
        view.put("error", run.getError());
        view.put("startedAt", run.getStartedAt() == null ? null : run.getStartedAt().toString());
        view.put("finishedAt", run.getFinishedAt() == null ? null : run.getFinishedAt().toString());
        var steps = view.putArray("steps");
        runSteps.findByRunIdOrderByStartedAtAsc(run.getId()).forEach(step -> {
            ObjectNode item = steps.addObject();
            item.put("id", step.getId());
            item.put("stepId", step.getStepId());
            item.put("status", step.getStatus());
            item.put("attempt", step.getAttempt());
            item.set("input", redactor.redactPayload(jsons.read(step.getInputJson())));
            item.set("output", redactor.redactPayload(jsons.read(step.getOutputJson())));
            item.put("error", step.getError());
            item.put("durationMs", step.getDurationMs() == null ? 0 : step.getDurationMs());
        });
        return view;
    }

    private ObjectNode stepDetail(JsonNode input, JsonNode output, String error, int attempt) {
        ObjectNode detail = jsons.mapper().createObjectNode();
        if (attempt > 0) {
            detail.put("attempt", attempt);
        }
        if (input != null) {
            detail.set("input", input);
        }
        if (output != null) {
            detail.set("output", output);
        }
        if (error != null) {
            detail.put("error", error);
        }
        return detail;
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(Math.max(0, ms));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
