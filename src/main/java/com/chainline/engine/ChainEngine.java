package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.audit.AuditService;
import com.chainline.config.ChainlineProperties;
import com.chainline.connector.FileConnector;
import com.chainline.connector.JdbcConnector;
import com.chainline.connector.JndiConnector;
import com.chainline.connector.RestConnector;
import com.chainline.connector.ScriptConnector;
import com.chainline.connector.SftpConnector;
import com.chainline.connector.StepResult;
import com.chainline.connector.StorageConnector;
import com.chainline.domain.EnvSecrets;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

@Service
public class ChainEngine {
    private static final Set<String> DB_KINDS = Set.of("mysql", "sqlserver", "snowflake", "oracle", "database", "h2");
    private static final Set<String> FILE_KINDS = Set.of("file", "sftp", "storage", "blob", "s3");
    private static final Set<String> JNDI_KINDS = Set.of("ad", "jndi", "ldap");
    private static final int MAX_SUBFLOW_DEPTH = 8;
    private final CatalogService catalog;
    private final RunRepository runs;
    private final RunStepRepository runSteps;
    private final Jsons jsons;
    private final TemplateResolver templates;
    private final RestConnector restConnector;
    private final JdbcConnector jdbcConnector;
    private final JndiConnector jndiConnector;
    private final ScriptConnector scriptConnector;
    private final FileConnector fileConnector;
    private final SftpConnector sftpConnector;
    private final StorageConnector storageConnector;
    private final CircuitBreaker circuitBreaker;
    private final AuditService audit;
    private final SecretRedactor redactor;
    private final ChainlineProperties properties;
    private final EnvSecrets envSecrets;
    private final WebhookAuth webhookAuth;
    private final WorkflowValidator validator;
    private final DryRunService dryRuns;
    private final ExecutorService executor;
    private final Semaphore workers;
    private final Set<String> activeRuns = ConcurrentHashMap.newKeySet();
    private final Object persistLock = new Object();
    private final Object failLock = new Object();
    private final ThreadLocal<Boolean> compensating = ThreadLocal.withInitial(() -> false);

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
            FileConnector fileConnector,
            SftpConnector sftpConnector,
            StorageConnector storageConnector,
            CircuitBreaker circuitBreaker,
            AuditService audit,
            SecretRedactor redactor,
            ChainlineProperties properties,
            EnvSecrets envSecrets,
            WebhookAuth webhookAuth,
            WorkflowValidator validator,
            DryRunService dryRuns) {
        this.catalog = catalog;
        this.runs = runs;
        this.runSteps = runSteps;
        this.jsons = jsons;
        this.templates = templates;
        this.restConnector = restConnector;
        this.jdbcConnector = jdbcConnector;
        this.jndiConnector = jndiConnector;
        this.scriptConnector = scriptConnector;
        this.fileConnector = fileConnector;
        this.sftpConnector = sftpConnector;
        this.storageConnector = storageConnector;
        this.circuitBreaker = circuitBreaker;
        this.audit = audit;
        this.redactor = redactor;
        this.properties = properties;
        this.envSecrets = envSecrets;
        this.webhookAuth = webhookAuth;
        this.validator = validator;
        this.dryRuns = dryRuns;
        this.executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("chainline-", 0).factory());
        this.workers = new Semaphore(Math.max(1, properties.getThreadPoolSize()));
    }

    @PreDestroy
    void shutdownWorkers() {
        executor.shutdownNow();
    }

    public ObjectNode handleWorkflowRun(String workflowId, JsonNode request) {
        return asObject(handleWorkflowRunResponse(workflowId, request).body());
    }

    public WorkflowResponse handleWorkflowRunResponse(String workflowId, JsonNode request) {
        String action = request.path("action").asText("start").toLowerCase(Locale.ROOT);
        if ("start".equals(action) && request.path("dryRun").asBoolean(false)) {
            return WorkflowResponse.runView(dryRuns.dryRun(workflowId, request));
        }
        ObjectNode runView = switch (action) {
            case "start" -> start(workflowId, request);
            case "pause", "resume", "cancel", "retrigger" -> {
                String runId = request.path("runId").asText(null);
                if (runId == null || runId.isBlank()) {
                    throw new ApiException(400, "runId is required in the body for " + action);
                }
                yield control(request);
            }
            default -> throw new ApiException(400, "action must be start, pause, resume, retrigger, or cancel");
        };
        if ("pause".equals(action) || "cancel".equals(action) || "retrigger".equals(action)) {
            return WorkflowResponse.runView(runView);
        }
        return callerResponse(workflowId, runView);
    }

    public ObjectNode startFromHook(String workflowId, JsonNode body) {
        return asObject(startFromHookResponse(workflowId, body).body());
    }

    private ObjectNode asObject(JsonNode body) {
        if (body instanceof ObjectNode object) {
            return object;
        }
        ObjectNode wrapper = jsons.mapper().createObjectNode();
        wrapper.set("result", body);
        return wrapper;
    }

    public WorkflowResponse startFromHookResponse(String workflowId, JsonNode body) {
        return startFromHookResponse(workflowId, body, name -> null, new byte[0]);
    }

    public WorkflowResponse startFromHookResponse(
            String workflowId, JsonNode body, WebhookAuth.HeaderLookup headers, byte[] rawBody) {
        WorkflowEntity workflow = catalog.requireWorkflow(workflowId);
        webhookAuth.verify(jsons.read(workflow.getDefinitionJson()), headers, rawBody);
        ObjectNode request = jsons.mapper().createObjectNode();
        request.put("action", "start");
        if (body != null && body.has("input")) {
            request.set("input", body.get("input"));
            if (body.has("async")) {
                request.set("async", body.get("async"));
            }
            if (body.has("idempotencyKey")) {
                request.set("idempotencyKey", body.get("idempotencyKey"));
            }
        } else {
            request.set("input", body == null || body.isNull() ? jsons.mapper().createObjectNode() : body);
        }
        return callerResponse(workflowId, start(workflowId, request));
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
            case "callback" -> callback(runId, request);
            case "cancel" -> cancel(runId);
            case "retrigger" -> retrigger(runId, request);
            default -> throw new ApiException(400, "action must be pause, resume, callback, retrigger, or cancel");
        };
    }

    public WorkflowResponse controlResponse(JsonNode request) {
        String action = request.path("action").asText("").toLowerCase(Locale.ROOT);
        ObjectNode runView = control(request);
        if (!"resume".equals(action) && !"callback".equals(action)) {
            return WorkflowResponse.runView(runView);
        }
        return callerResponse(runView.path("workflowId").asText(), runView);
    }

    public WorkflowResponse callerResponse(String workflowId, ObjectNode runView) {
        WorkflowEntity workflow = catalog.requireWorkflow(workflowId);
        return WorkflowResponse.from(jsons.read(workflow.getDefinitionJson()), runView, templates);
    }

    public ObjectNode start(String workflowId, JsonNode request) {
        WorkflowEntity workflow = catalog.requireWorkflow(workflowId);
        if (!workflow.isEnabled()) {
            throw new ApiException(409, "Workflow is disabled");
        }
        String idempotencyKey = request.path("idempotencyKey").asText(null);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            var existing = runs.findByWorkflowIdAndIdempotencyKey(workflowId, idempotencyKey);
            if (existing.isPresent()) {
                return toRunView(existing.get());
            }
        }
        JsonNode definition = jsons.read(workflow.getDefinitionJson());
        validator.requireValid(definition, true);
        JsonNode input = request.has("input") ? request.get("input") : jsons.mapper().createObjectNode();
        String invalid = InputValidator.validate(definition.path("input"), input);
        if (invalid != null) {
            throw new ApiException(400, "INPUT_INVALID", invalid, false, null);
        }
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
        if ("succeeded".equals(run.getStatus()) || "paused".equals(run.getStatus()) || "cancelled".equals(run.getStatus())) {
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

    public ObjectNode cancel(String runId) {
        RunEntity run = requireRun(runId);
        if ("succeeded".equals(run.getStatus()) || "failed".equals(run.getStatus()) || "cancelled".equals(run.getStatus())) {
            throw new ApiException(409, "Run cannot be cancelled from status " + run.getStatus());
        }
        run.setCancelRequested(true);
        if (!activeRuns.contains(runId) || "paused".equals(run.getStatus())) {
            cancelRun(run, run.getCurrentStepId(), (ObjectNode) jsons.read(run.getContextJson()));
        } else {
            runs.save(run);
            audit.record("run.cancel", "run", run.getId(), run.getId(), Map.of("currentStepId", String.valueOf(run.getCurrentStepId())));
        }
        return toRunView(requireRun(runId));
    }

    public void failTimedOutWaits() {
        for (RunEntity run : runs.findByStatus("paused")) {
            JsonNode context = jsons.read(run.getContextJson());
            long deadlineMs = context.path("wait").path("deadlineMs").asLong(0);
            if (deadlineMs <= 0 || System.currentTimeMillis() <= deadlineMs) {
                continue;
            }
            if (activeRuns.contains(run.getId())) {
                continue;
            }
            WorkflowEntity workflow = catalog.requireWorkflow(run.getWorkflowId());
            failRun(run, jsons.read(workflow.getDefinitionJson()), run.getCurrentStepId(), "Wait timed out", new ArrayList<>());
        }
    }

    public ObjectNode resume(String runId, JsonNode request) {
        RunEntity run = requireRun(runId);
        if ("cancelled".equals(run.getStatus())) {
            throw new ApiException(409, "Cancelled runs cannot be resumed");
        }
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

    public ObjectNode retrigger(String runId, JsonNode request) {
        RunEntity run = requireRun(runId);
        if (!"succeeded".equals(run.getStatus())) {
            throw new ApiException(409, "Only a succeeded run can be retriggered");
        }
        ObjectNode startRequest = jsons.mapper().createObjectNode();
        startRequest.put("action", "start");
        startRequest.set("input", jsons.read(run.getInputJson()));
        if (request != null && request.has("async")) {
            startRequest.set("async", request.get("async"));
        }
        if (request != null && request.has("idempotencyKey")) {
            String key = request.path("idempotencyKey").asText("");
            if (!key.isBlank() && key.equals(run.getIdempotencyKey())) {
                throw new ApiException(409, "Retrigger needs a new idempotency key");
            }
            if (!key.isBlank()) {
                startRequest.put("idempotencyKey", key);
            }
        }
        ObjectNode started = start(run.getWorkflowId(), startRequest);
        ObjectNode detail = jsons.mapper().createObjectNode();
        detail.put("workflowId", run.getWorkflowId());
        detail.put("sourceRunId", run.getId());
        detail.put("runId", started.path("id").asText());
        audit.record("run.retrigger", "run", started.path("id").asText(), started.path("id").asText(), detail);
        return started;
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
        return listRuns(null, null);
    }

    public java.util.List<ObjectNode> listRuns(String workflowId, String status) {
        return listRuns(workflowId, status, 100, 0);
    }

    public java.util.List<ObjectNode> listRuns(String workflowId, String status, int limit, int offset) {
        boolean hasWorkflow = workflowId != null && !workflowId.isBlank();
        boolean hasStatus = status != null && !status.isBlank();
        java.util.List<RunEntity> found;
        if (hasWorkflow && hasStatus) {
            found = runs.findByWorkflowIdAndStatusOrderByStartedAtDesc(workflowId, status);
        } else if (hasWorkflow) {
            found = runs.findByWorkflowIdOrderByStartedAtDesc(workflowId);
        } else if (hasStatus) {
            found = runs.findByStatusOrderByStartedAtDesc(status);
        } else {
            found = runs.findAllByOrderByStartedAtDesc();
        }
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 100));
        int safeOffset = Math.max(0, offset);
        return found.stream().skip(safeOffset).limit(safeLimit).map(this::toRunView).toList();
    }

    private void execute(RunEntity run, WorkflowEntity workflow, boolean resume) {
        if ("cancelled".equals(run.getStatus()) || run.isCancelRequested()) {
            cancelRun(run, run.getCurrentStepId(), (ObjectNode) jsons.read(run.getContextJson()));
            return;
        }
        JsonNode definition = jsons.read(workflow.getDefinitionJson());
        JsonNode steps = definition.path("steps");
        if (countSteps(steps) > properties.getMaxSteps()) {
            failRun(run, definition, null, "Workflow exceeds max steps", new ArrayList<>());
            return;
        }
        ObjectNode context = (ObjectNode) jsons.read(run.getContextJson());
        if (!context.has("steps")) {
            context.set("steps", jsons.mapper().createObjectNode());
        }
        if (!context.has("vars") || !context.get("vars").isObject()) {
            context.set("vars", initialVariables(definition, context));
        }
        Exec exec = new Exec(run, workflow.getId(), definition, context, resume);
        long timeoutMs = definition.path("timeoutMs").asLong(0);
        if (timeoutMs > 0 && run.getStartedAt() != null) {
            exec.deadlineMs = run.getStartedAt().toEpochMilli() + timeoutMs;
        }
        boolean parallelWorkflow = "parallel".equalsIgnoreCase(definition.path("mode").asText("serial"));
        StepOutcome outcome = parallelWorkflow
                ? runParallelChildren(exec, steps, "", definition, maxConcurrency(definition, steps.size()), null)
                : runSteps(exec, steps, "", definition);
        if (parallelWorkflow && outcome == StepOutcome.PAUSED) {
            pauseRun(requireRun(run.getId()), exec.run.getCurrentStepId(), exec.context);
            return;
        }
        if (parallelWorkflow && outcome == StepOutcome.CANCELLED) {
            cancelRun(requireRun(run.getId()), exec.run.getCurrentStepId(), exec.context);
            return;
        }
        if (parallelWorkflow && outcome == StepOutcome.FAILED) {
            fail(exec, exec.run.getFailedStepId(), exec.run.getError() == null ? "Parallel workflow failed" : exec.run.getError());
            return;
        }
        if (outcome == StepOutcome.PAUSED || outcome == StepOutcome.FAILED || outcome == StepOutcome.CANCELLED) {
            return;
        }
        run = requireRun(run.getId());
        if ("cancelled".equals(run.getStatus()) || run.isCancelRequested()) {
            cancelRun(run, run.getCurrentStepId(), exec.context);
            return;
        }
        run.setStatus("succeeded");
        run.setCurrentStepId(null);
        run.setFailedStepId(null);
        run.setFinishedAt(Instant.now());
        run.setContextJson(jsons.write(exec.context));
        saveRun(run);
        ObjectNode succeedDetail = jsons.mapper().createObjectNode();
        succeedDetail.set("output", exec.context);
        audit.record("run.succeed", "run", run.getId(), run.getId(), succeedDetail);
    }

    private StepOutcome runSteps(Exec exec, JsonNode steps, String prefix, JsonNode definition) {
        if (steps == null || !steps.isArray()) {
            return fail(exec, null, "steps must be an array");
        }
        for (JsonNode step : steps) {
            if (timedOut(exec)) {
                return fail(exec, exec.run.getCurrentStepId(), "Workflow timed out");
            }
            String stepId = step.path("id").asText(null);
            if (stepId == null || stepId.isBlank()) {
                return fail(exec, null, "Each step requires an id");
            }
            String storedId = storedId(prefix, stepId);
            RunStepEntity existing = findStep(exec.run.getId(), storedId);
            if (existing != null && done(existing.getStatus())) {
                restoreOutput(exec, stepId, existing);
                continue;
            }
            StepOutcome stopped = stopIfRequested(exec, storedId);
            if (stopped != null) {
                return stopped;
            }
            exec.run.setCurrentStepId(storedId);
            saveRun(exec.run);
            StepOutcome outcome = dispatch(exec, step, storedId, stepId, definition);
            if (outcome == StepOutcome.PAUSED || outcome == StepOutcome.FAILED || outcome == StepOutcome.CANCELLED) {
                return outcome;
            }
        }
        return StepOutcome.SUCCEEDED;
    }

    private StepOutcome dispatch(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        String type = stepType(step);
        if (!conditionPasses(step.path("when"), exec.context) && !"if".equals(type)) {
            return skip(exec, storedId, stepId, step);
        }
        return switch (type) {
            case "foreach" -> runForEach(exec, step, storedId, stepId, definition);
            case "if" -> runIf(exec, step, storedId, stepId, definition);
            case "switch" -> runSwitch(exec, step, storedId, stepId, definition);
            case "parallel" -> runParallel(exec, step, storedId, stepId, definition);
            case "serial" -> runSerial(exec, step, storedId, stepId, definition);
            case "workflow" -> runSubflow(exec, step, storedId, stepId);
            case "map" -> runMap(exec, step, storedId, stepId);
            case "transform" -> runTransform(exec, step, storedId, stepId);
            case "set" -> runSet(exec, step, storedId, stepId);
            case "paginate" -> runPaginate(exec, step, storedId, stepId, definition);
            case "poll" -> runPoll(exec, step, storedId, stepId, definition);
            case "try" -> runTry(exec, step, storedId, stepId, definition);
            case "delay" -> runDelay(exec, step, storedId, stepId);
            case "while" -> runWhile(exec, step, storedId, stepId, definition);
            case "wait" -> runWait(exec, step, storedId, stepId);
            case "filter", "flatten", "groupby", "aggregate", "chunk" -> runArray(exec, step, storedId, stepId, type);
            case "transaction" -> runTransaction(exec, step, storedId, stepId);
            default -> runConnector(exec, step, storedId, stepId, definition);
        };
    }

    private StepOutcome runIf(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode when = step.has("when") ? step.get("when") : step.get("if");
        boolean matched = conditionPasses(when, exec.context);
        String branch = matched ? "then" : "else";
        JsonNode branchSteps = step.path(branch);
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        if (branchSteps.isArray() && !branchSteps.isEmpty()) {
            StepOutcome outcome = runSteps(exec, branchSteps, storedId + "." + branch, definition);
            if (outcome != StepOutcome.SUCCEEDED) {
                if (outcome == StepOutcome.FAILED) {
                    saveStep(exec.run.getId(), storedId, "failed", 1, step, branchOutput(exec, branchSteps, branch), exec.run.getError(), started, Instant.now());
                }
                return outcome;
            }
        }
        ObjectNode output = branchOutput(exec, branchSteps, branch);
        return succeedControl(exec, storedId, stepId, step, output, started);
    }

    private StepOutcome runSwitch(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode on = resolveSwitchValue(step.has("on") ? step.get("on") : step.get("switch"), exec.context);
        JsonNode cases = step.path("cases");
        JsonNode matchedSteps = null;
        String matched = "default";
        if (cases.isArray()) {
            for (int i = 0; i < cases.size(); i++) {
                JsonNode candidate = cases.get(i);
                if (switchMatches(candidate, on, exec.context)) {
                    matchedSteps = candidate.path("steps");
                    matched = candidate.has("equals") ? candidate.path("equals").asText() : "case-" + i;
                    break;
                }
            }
        }
        if (matchedSteps == null) {
            matchedSteps = step.path("default");
        }
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        String prefix = storedId + "." + matched.replaceAll("[^A-Za-z0-9_-]", "_");
        if (matchedSteps != null && matchedSteps.isArray() && !matchedSteps.isEmpty()) {
            StepOutcome outcome = runSteps(exec, matchedSteps, prefix, definition);
            if (outcome != StepOutcome.SUCCEEDED) {
                if (outcome == StepOutcome.FAILED) {
                    ObjectNode failed = branchOutput(exec, matchedSteps, matched);
                    failed.set("on", on);
                    saveStep(exec.run.getId(), storedId, "failed", 1, step, failed, exec.run.getError(), started, Instant.now());
                }
                return outcome;
            }
        }
        ObjectNode output = branchOutput(exec, matchedSteps, matched);
        output.set("on", on);
        return succeedControl(exec, storedId, stepId, step, output, started);
    }

    private StepOutcome runSerial(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode children = step.path("steps");
        if (!children.isArray() || children.isEmpty()) {
            return fail(exec, storedId, "serial requires a non-empty steps array");
        }
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        StepOutcome outcome = runSteps(exec, children, storedId, definition);
        ObjectNode output = serialOutput(exec, children);
        if (outcome == StepOutcome.PAUSED) {
            saveStep(exec.run.getId(), storedId, "running", 1, step, output, null, started, Instant.now());
            return outcome;
        }
        if (outcome == StepOutcome.FAILED) {
            saveStep(exec.run.getId(), storedId, "failed", 1, step, output, exec.run.getError(), started, Instant.now());
            return outcome;
        }
        return succeedControl(exec, storedId, stepId, step, output, started);
    }

    private StepOutcome runParallel(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode children = step.path("steps");
        if (!children.isArray() || children.isEmpty()) {
            return fail(exec, storedId, "parallel requires a non-empty steps array");
        }
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        ObjectNode joined = jsons.mapper().createObjectNode();
        joined.put("mode", "parallel");
        StepOutcome combined = runParallelChildren(exec, children, storedId, definition, maxConcurrency(step, children.size()), joined);
        if (combined == StepOutcome.PAUSED) {
            saveStep(exec.run.getId(), storedId, "running", 1, step, joined, null, started, Instant.now());
            pauseRun(requireRun(exec.run.getId()), storedId, exec.context);
            return StepOutcome.PAUSED;
        }
        if (combined == StepOutcome.CANCELLED) {
            saveStep(exec.run.getId(), storedId, "running", 1, step, joined, null, started, Instant.now());
            cancelRun(requireRun(exec.run.getId()), storedId, exec.context);
            return StepOutcome.CANCELLED;
        }
        if (combined == StepOutcome.FAILED) {
            saveStep(exec.run.getId(), storedId, "failed", 1, step, joined, exec.run.getError(), started, Instant.now());
            return fail(exec, storedId, exec.run.getError() == null ? "Parallel step failed" : exec.run.getError());
        }
        return succeedControl(exec, storedId, stepId, step, joined, started);
    }

    private StepOutcome runParallelChildren(
            Exec exec,
            JsonNode children,
            String prefix,
            JsonNode definition,
            int maxConcurrency,
            ObjectNode joined) {
        if (children == null || !children.isArray() || children.isEmpty()) {
            return fail(exec, prefix, "parallel requires a non-empty steps array");
        }
        Semaphore limit = new Semaphore(Math.max(1, maxConcurrency));
        List<Future<ChildResult>> futures = new ArrayList<>();
        boolean pauseRequested = false;
        for (JsonNode child : children) {
            String childId = child.path("id").asText(null);
            if (childId == null || childId.isBlank()) {
                return fail(exec, prefix, "Each step requires an id");
            }
            exec.run = requireRun(exec.run.getId());
            if (exec.run.isCancelRequested() || exec.run.isPauseRequested()) {
                pauseRequested = true;
                break;
            }
            ObjectNode childContext = exec.context.deepCopy();
            futures.add(executor.submit(() -> {
                limit.acquireUninterruptibly();
                try {
                    Exec childExec = new Exec(requireRun(exec.run.getId()), exec.workflowId, definition, childContext, exec.resume);
                    childExec.joinChild = true;
                    childContext.path("steps").fieldNames().forEachRemaining(childExec.baselineSteps::add);
                    childExec.compensations = exec.compensations;
                    childExec.workflowStack.clear();
                    childExec.workflowStack.addAll(exec.workflowStack);
                    StepOutcome outcome = runSteps(childExec, jsons.mapper().createArrayNode().add(child), prefix, definition);
                    JsonNode output = childContext.path("steps").path(childId);
                    return new ChildResult(childId, outcome, output, childExec.run.getError(), childContext);
                } finally {
                    limit.release();
                }
            }));
        }
        String error = null;
        boolean cancelled = requireRun(exec.run.getId()).isCancelRequested();
        StepOutcome combined = cancelled ? StepOutcome.CANCELLED : pauseRequested ? StepOutcome.PAUSED : StepOutcome.SUCCEEDED;
        for (Future<ChildResult> future : futures) {
            try {
                ChildResult result = future.get();
                JsonNode output = result.output == null ? jsons.mapper().nullNode() : result.output;
                if (joined != null) {
                    joined.set(result.stepId, output);
                }
                mergeChildOutputs(exec, result);
                if (result.outcome == StepOutcome.FAILED) {
                    combined = StepOutcome.FAILED;
                    error = result.error;
                } else if (result.outcome == StepOutcome.CANCELLED && combined != StepOutcome.FAILED) {
                    combined = StepOutcome.CANCELLED;
                } else if (result.outcome == StepOutcome.PAUSED && combined != StepOutcome.FAILED && combined != StepOutcome.CANCELLED) {
                    combined = StepOutcome.PAUSED;
                }
            } catch (Exception ex) {
                combined = StepOutcome.FAILED;
                error = ex.getMessage();
            }
        }
        exec.context.set("steps", exec.stepOutputs());
        if (combined == StepOutcome.FAILED) {
            exec.run = requireRun(exec.run.getId());
            exec.run.setError(error);
            saveContext(exec);
        }
        return combined;
    }

    private StepOutcome runSubflow(Exec exec, JsonNode step, String storedId, String stepId) {
        JsonNode resolved = templates.resolve(step, exec.context);
        String workflowId = resolved.path("workflowId").asText(null);
        if (workflowId == null || workflowId.isBlank()) {
            return fail(exec, storedId, "workflow step requires workflowId");
        }
        if (exec.workflowStack.contains(workflowId) || exec.workflowStack.size() >= MAX_SUBFLOW_DEPTH) {
            return fail(exec, storedId, "Sub-workflow recursion is not allowed: " + workflowId);
        }
        WorkflowEntity child = catalog.requireWorkflow(workflowId);
        JsonNode childDefinition = jsons.read(child.getDefinitionJson());
        JsonNode mappedInput = resolved.has("input") ? resolved.get("input") : exec.context.path("input");
        JsonNode parentInput = exec.context.get("input");
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolved, null, null, 0));
        exec.workflowStack.add(workflowId);
        exec.context.set("input", mappedInput);
        StepOutcome outcome;
        try {
            outcome = runSteps(exec, childDefinition.path("steps"), storedId, childDefinition);
        } finally {
            exec.workflowStack.remove(workflowId);
            exec.context.set("input", parentInput);
        }
        if (outcome != StepOutcome.SUCCEEDED) {
            if (outcome == StepOutcome.FAILED) {
                saveStep(exec.run.getId(), storedId, "failed", 1, resolved, branchOutput(exec, childDefinition.path("steps"), workflowId), exec.run.getError(), started, Instant.now());
            }
            return outcome;
        }
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("workflowId", workflowId);
        output.set("input", mappedInput);
        output.set("steps", branchOutput(exec, childDefinition.path("steps"), workflowId).path("steps"));
        return succeedControl(exec, storedId, stepId, resolved, output, started);
    }

    public ObjectNode callback(String runId, JsonNode request) {
        RunEntity run = requireRun(runId);
        if (!"paused".equals(run.getStatus())) {
            throw new ApiException(409, "Callback requires a paused run");
        }
        ObjectNode context = (ObjectNode) jsons.read(run.getContextJson());
        long deadlineMs = context.path("wait").path("deadlineMs").asLong(0);
        if (deadlineMs > 0 && System.currentTimeMillis() > deadlineMs) {
            WorkflowEntity workflow = catalog.requireWorkflow(run.getWorkflowId());
            failRun(run, jsons.read(workflow.getDefinitionJson()), run.getCurrentStepId(), "Wait timed out", new ArrayList<>());
            throw new ApiException(409, "Wait timed out");
        }
        ObjectNode callbacks = context.has("callbacks") && context.get("callbacks").isObject()
                ? (ObjectNode) context.get("callbacks")
                : context.putObject("callbacks");
        String stepId = run.getCurrentStepId();
        JsonNode payload = request.has("payload") ? request.get("payload") : request.path("input");
        callbacks.set(stepId == null ? "wait" : stepId, payload == null || payload.isMissingNode()
                ? jsons.mapper().createObjectNode()
                : payload);
        run.setContextJson(jsons.write(context));
        runs.save(run);
        audit.record("run.callback", "run", run.getId(), run.getId(), Map.of("stepId", String.valueOf(stepId)));
        return resume(runId, request);
    }

    private StepOutcome runTry(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode trySteps = step.has("try") ? step.get("try") : step.get("steps");
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        exec.inTry = true;
        StepOutcome outcome = trySteps != null && trySteps.isArray()
                ? runSteps(exec, trySteps, storedId + ".try", definition)
                : StepOutcome.SUCCEEDED;
        exec.inTry = false;
        String error = exec.run.getError();
        boolean caught = false;
        if (outcome == StepOutcome.FAILED && step.path("catch").isArray()) {
            exec.context.put("error", error == null ? "try failed" : error);
            outcome = runSteps(exec, step.get("catch"), storedId + ".catch", definition);
            caught = outcome == StepOutcome.SUCCEEDED;
            exec.context.remove("error");
        }
        StepOutcome finallyOutcome = StepOutcome.SUCCEEDED;
        if (step.path("finally").isArray()) {
            finallyOutcome = runSteps(exec, step.get("finally"), storedId + ".finally", definition);
        }
        if (finallyOutcome != StepOutcome.SUCCEEDED) {
            return finallyOutcome;
        }
        if (outcome == StepOutcome.PAUSED) {
            return outcome;
        }
        if (outcome == StepOutcome.FAILED && !caught) {
            return fail(exec, storedId, error == null ? "try step failed" : error);
        }
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("caught", caught);
        output.set("try", branchOutput(exec, trySteps, "try").path("steps"));
        if (caught) {
            output.set("catch", branchOutput(exec, step.get("catch"), "catch").path("steps"));
        }
        if (step.path("finally").isArray()) {
            output.set("finally", branchOutput(exec, step.get("finally"), "finally").path("steps"));
        }
        exec.run.setError(null);
        exec.run.setFailedStepId(null);
        return succeedControl(exec, storedId, stepId, step, output, started);
    }

    private StepOutcome runSet(Exec exec, JsonNode step, String storedId, String stepId) {
        JsonNode source = step.has("variables") ? step.get("variables") : step.get("value");
        if (source == null || !source.isObject()) {
            return fail(exec, storedId, "set step requires a variables object");
        }
        Instant started = Instant.now();
        JsonNode resolvedStep = templates.resolve(step, exec.context);
        JsonNode resolved = templates.resolve(source, exec.context);
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolvedStep, null, null, 0));
        ObjectNode vars = vars(exec.context);
        resolved.fields().forEachRemaining(entry -> vars.set(entry.getKey(), entry.getValue()));
        exec.context.set("vars", vars);
        ObjectNode output = jsons.mapper().createObjectNode();
        output.set("vars", vars.deepCopy());
        return succeedControl(exec, storedId, stepId, resolvedStep, output, started);
    }

    private StepOutcome runDelay(Exec exec, JsonNode step, String storedId, String stepId) {
        JsonNode resolved = templates.resolve(step, exec.context);
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolved, null, null, 0));
        long delayMs;
        try {
            delayMs = DelaySpec.delayMs(resolved, System.currentTimeMillis(), properties.getMaxDelayMs());
        } catch (IllegalArgumentException ex) {
            return fail(exec, storedId, ex.getMessage());
        }
        sleepDelay(exec, delayMs);
        if (timedOut(exec)) {
            return fail(exec, storedId, "Workflow timed out");
        }
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("delayedMs", delayMs);
        return succeedControl(exec, storedId, stepId, resolved, output, started);
    }

    private ObjectNode initialVariables(JsonNode definition, ObjectNode context) {
        ObjectNode vars = jsons.mapper().createObjectNode();
        JsonNode declared = definition.path("variables");
        if (declared.isObject()) {
            JsonNode resolved = templates.resolve(declared, context);
            if (resolved.isObject()) {
                resolved.fields().forEachRemaining(entry -> vars.set(entry.getKey(), entry.getValue()));
            }
        }
        return vars;
    }

    private ObjectNode vars(ObjectNode context) {
        if (context.has("vars") && context.get("vars").isObject()) {
            return (ObjectNode) context.get("vars");
        }
        ObjectNode vars = jsons.mapper().createObjectNode();
        context.set("vars", vars);
        return vars;
    }

    private void sleepDelay(Exec exec, long delayMs) {
        long deadline = System.currentTimeMillis() + Math.max(0, delayMs);
        while (System.currentTimeMillis() < deadline) {
            if (timedOut(exec)) {
                return;
            }
            RunEntity latest = requireRun(exec.run.getId());
            if (latest.isCancelRequested() || "cancelled".equals(latest.getStatus())) {
                return;
            }
            sleep(Math.min(200, deadline - System.currentTimeMillis()));
        }
    }

    private StepOutcome runWhile(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode inner = step.path("steps");
        if (!inner.isArray() || inner.isEmpty()) {
            return fail(exec, storedId, "while requires a non-empty steps array");
        }
        int maxIterations = Math.max(1, Math.min(100, step.path("maxIterations").asInt(25)));
        JsonNode condition = step.has("while") ? step.get("while") : step.get("until");
        if (condition == null || condition.isMissingNode() || condition.isNull()) {
            return fail(exec, storedId, "while requires a while or until condition");
        }
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        ArrayNode iterations = jsons.mapper().createArrayNode();
        int count = 0;
        while (count < maxIterations && conditionPasses(condition, exec.context)) {
            if (timedOut(exec)) {
                return fail(exec, storedId, "Workflow timed out");
            }
            exec.context.put("iteration", count);
            StepOutcome outcome = runSteps(exec, inner, storedId + "[" + count + "]", definition);
            ObjectNode item = iterations.addObject();
            item.put("index", count);
            item.set("steps", branchOutput(exec, inner, "while").path("steps"));
            if (outcome != StepOutcome.SUCCEEDED) {
                saveStep(exec.run.getId(), storedId, outcome == StepOutcome.PAUSED || outcome == StepOutcome.CANCELLED ? "running" : "failed", 1, step, iterations, exec.run.getError(), started, Instant.now());
                return outcome;
            }
            count++;
        }
        if (count >= maxIterations && conditionPasses(condition, exec.context)) {
            return fail(exec, storedId, "while exceeded maxIterations");
        }
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("iterations", count);
        output.set("results", iterations);
        exec.context.remove("iteration");
        return succeedControl(exec, storedId, stepId, step, output, started);
    }

    private StepOutcome runWait(Exec exec, JsonNode step, String storedId, String stepId) {
        JsonNode callback = exec.context.path("callbacks").path(storedId);
        Instant started = Instant.now();
        long timeoutMs = step.path("timeoutMs").asLong(0);
        long deadlineMs = exec.context.path("wait").path("deadlineMs").asLong(0);
        if (deadlineMs > 0 && System.currentTimeMillis() > deadlineMs && (callback.isMissingNode() || callback.isNull())) {
            return fail(exec, storedId, "Wait timed out");
        }
        if (!callback.isMissingNode() && !callback.isNull()) {
            exec.context.remove("wait");
            ObjectNode output = jsons.mapper().createObjectNode();
            output.set("callback", callback);
            return succeedControl(exec, storedId, stepId, step, output, started);
        }
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        ObjectNode waiting = jsons.mapper().createObjectNode().put("waiting", true);
        if (timeoutMs > 0) {
            ObjectNode wait = exec.context.putObject("wait");
            wait.put("stepId", storedId);
            wait.put("deadlineMs", System.currentTimeMillis() + timeoutMs);
            waiting.put("timeoutMs", timeoutMs);
        }
        saveStep(exec.run.getId(), storedId, "running", 1, step, waiting, null, started, Instant.now());
        pauseRun(requireRun(exec.run.getId()), storedId, exec.context);
        return StepOutcome.PAUSED;
    }

    private StepOutcome runArray(Exec exec, JsonNode step, String storedId, String stepId, String type) {
        Instant started = Instant.now();
        JsonNode resolved = templates.resolve(step, exec.context);
        JsonNode source = resolved.has("items") ? resolved.get("items") : resolved.get("from");
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolved, null, null, 0));
        try {
            ArrayNode items = ArrayOps.requireArray(source, type);
            JsonNode output = switch (type) {
                case "filter" -> ArrayOps.filter(jsons.mapper(), items, resolved.get("where"), templates);
                case "flatten" -> ArrayOps.flatten(jsons.mapper(), items);
                case "groupby" -> ArrayOps.groupBy(jsons.mapper(), items, resolved.path("by").asText(""), templates);
                case "aggregate" -> ArrayOps.aggregate(jsons.mapper(), items, resolved.path("op").asText("count"), resolved.path("path").asText(""), templates);
                case "chunk" -> ArrayOps.chunk(jsons.mapper(), items, resolved.path("size").asInt(50));
                default -> items;
            };
            StepResult checked = AssertionGuard.apply(resolved, EmptyResultGuard.apply(resolved, StepResult.ok(output), templates), templates);
            if (!checked.success()) {
                saveStep(exec.run.getId(), storedId, "failed", 1, resolved, checked.output(), checked.error(), started, Instant.now());
                return fail(exec, storedId, checked.error());
            }
            return succeedControl(exec, storedId, stepId, resolved, checked.output(), started);
        } catch (Exception ex) {
            return fail(exec, storedId, ex.getMessage());
        }
    }

    private StepOutcome runTransaction(Exec exec, JsonNode step, String storedId, String stepId) {
        JsonNode resolved = templates.resolve(step, exec.context);
        String connectionId = resolved.path("connectionId").asText(null);
        if (connectionId == null) {
            return fail(exec, storedId, "transaction requires connectionId");
        }
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolved, null, null, 0));
        ConnectionEntity connection = catalog.requireConnection(connectionId);
        JsonNode config = envSecrets.resolve(jsons.read(connection.getConfigJson()));
        StepResult result = jdbcConnector.executeTransaction(connectionId, connection.getKind(), config, resolved.path("steps"));
        if (!result.success()) {
            saveStep(exec.run.getId(), storedId, "failed", 1, resolved, result.output(), result.error(), started, Instant.now());
            return fail(exec, storedId, result.error());
        }
        return succeedControl(exec, storedId, stepId, resolved, result.output(), started);
    }

    private boolean timedOut(Exec exec) {
        return exec.deadlineMs > 0 && System.currentTimeMillis() > exec.deadlineMs;
    }

    private String nextLink(JsonNode output) {
        String header = output.path("headers").path("link").asText(output.path("headers").path("Link").asText(""));
        if (header.isBlank()) {
            return null;
        }
        for (String part : header.split(",")) {
            String piece = part.trim();
            if (piece.contains("rel=\"next\"") || piece.contains("rel=next")) {
                int start = piece.indexOf('<');
                int end = piece.indexOf('>');
                if (start >= 0 && end > start) {
                    return piece.substring(start + 1, end);
                }
            }
        }
        return null;
    }

    private StepOutcome runMap(Exec exec, JsonNode step, String storedId, String stepId) {
        JsonNode source = step.has("value") ? step.get("value") : step.get("output");
        if (source == null || source.isMissingNode()) {
            return fail(exec, storedId, "map step requires value");
        }
        Instant started = Instant.now();
        JsonNode resolvedStep = templates.resolve(step, exec.context);
        JsonNode mapped = templates.resolve(source, exec.context);
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolvedStep, null, null, 0));
        StepResult result = AssertionGuard.apply(resolvedStep, EmptyResultGuard.apply(resolvedStep, StepResult.ok(mapped), templates), templates);
        if (!result.success()) {
            saveStep(exec.run.getId(), storedId, "failed", 1, resolvedStep, result.output(), result.error(), started, Instant.now());
            return fail(exec, storedId, result.error());
        }
        return succeedControl(exec, storedId, stepId, resolvedStep, result.output(), started);
    }

    private StepOutcome runTransform(Exec exec, JsonNode step, String storedId, String stepId) {
        JsonNode source = step.has("value") ? step.get("value") : step.get("output");
        if (source == null || source.isMissingNode()) {
            return fail(exec, storedId, "transform step requires value");
        }
        Instant started = Instant.now();
        JsonNode resolvedStep = templates.resolve(step, exec.context);
        JsonNode mapped = TransformSupport.apply(templates.resolve(source, exec.context), resolvedStep, jsons.mapper());
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolvedStep, null, null, 0));
        StepResult result = AssertionGuard.apply(resolvedStep, EmptyResultGuard.apply(resolvedStep, StepResult.ok(mapped), templates), templates);
        if (!result.success()) {
            saveStep(exec.run.getId(), storedId, "failed", 1, resolvedStep, result.output(), result.error(), started, Instant.now());
            return fail(exec, storedId, result.error());
        }
        return succeedControl(exec, storedId, stepId, resolvedStep, result.output(), started);
    }

    private StepOutcome runPaginate(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        int maxPages = Math.max(1, step.path("maxPages").asInt(20));
        int pageSize = Math.max(1, step.path("pageSize").asInt(50));
        String style = step.path("style").asText("cursor").toLowerCase(Locale.ROOT);
        String itemsPath = step.path("items").asText("body.items");
        String nextPath = step.path("next").asText("body.next");
        ArrayNode items = jsons.mapper().createArrayNode();
        ObjectNode page = jsons.mapper().createObjectNode();
        page.put("index", "page".equals(style) ? step.path("startPage").asInt(1) : 0);
        page.put("number", page.path("index").asInt());
        page.put("cursor", "");
        page.put("offset", 0);
        page.put("size", pageSize);
        exec.context.set("page", page);
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        int pages = 0;
        try {
            for (int index = 0; index < maxPages; index++) {
                if ("page".equals(style)) {
                    int number = step.path("startPage").asInt(1) + index;
                    page.put("index", number);
                    page.put("number", number);
                    page.put("offset", (number - step.path("startPage").asInt(1)) * pageSize);
                } else {
                    page.put("index", index);
                    page.put("number", index);
                    page.put("offset", index * pageSize);
                }
                exec.context.set("page", page);
                ObjectNode resolved = (ObjectNode) templates.resolve(step, exec.context);
                if ("link".equals(style) && page.hasNonNull("nextUrl") && !page.path("nextUrl").asText("").isBlank()) {
                    resolved.put("path", page.path("nextUrl").asText());
                }
                StepResult last = runResolvedStep(exec.run, definition, resolved, exec.context, storedId + ".page" + index);
                if (!last.success()) {
                    return fail(exec, storedId, last.error());
                }
                JsonNode pageItems = templates.lookup(itemsPath, last.output());
                int pageCount = 0;
                if (pageItems != null && pageItems.isArray()) {
                    pageItems.forEach(items::add);
                    pageCount = pageItems.size();
                }
                pages++;
                JsonNode next = templates.lookup(nextPath, last.output());
                boolean done = switch (style) {
                    case "page", "offset" -> pageCount < pageSize;
                    case "link" -> {
                        String link = nextLink(last.output());
                        page.put("nextUrl", link == null ? "" : link);
                        yield link == null || link.isBlank();
                    }
                    default -> missing(next) || next.asText("").isBlank();
                };
                if (done) {
                    ObjectNode output = jsons.mapper().createObjectNode();
                    output.put("pages", pages);
                    output.put("count", items.size());
                    output.set("items", items);
                    JsonNode resolvedStep = templates.resolve(step, exec.context);
                    StepResult checked = AssertionGuard.apply(resolvedStep, EmptyResultGuard.apply(resolvedStep, StepResult.ok(output), templates), templates);
                    if (!checked.success()) {
                        saveStep(exec.run.getId(), storedId, "failed", 1, resolvedStep, checked.output(), checked.error(), started, Instant.now());
                        return fail(exec, storedId, checked.error());
                    }
                    return succeedControl(exec, storedId, stepId, resolvedStep, checked.output(), started);
                }
                if (!missing(next)) {
                    page.put("cursor", next.asText());
                }
            }
            return fail(exec, storedId, "paginate exceeded maxPages");
        } finally {
            exec.context.remove("page");
        }
    }

    private StepOutcome runPoll(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        int maxAttempts = Math.max(1, step.path("maxAttempts").asInt(10));
        int intervalMs = Math.max(0, step.path("intervalMs").asInt(500));
        JsonNode until = step.get("until");
        if (until == null || until.isNull() || until.isMissingNode()) {
            return fail(exec, storedId, "poll requires until");
        }
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(step, null, null, 0));
        StepResult last = StepResult.fail("Poll did not run", null);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            StepOutcome stopped = stopIfRequested(exec, storedId);
            if (stopped != null) {
                return stopped;
            }
            JsonNode resolved = templates.resolve(step, exec.context);
            last = runResolvedStep(exec.run, definition, resolved, exec.context, storedId + ".attempt" + attempt);
            if (last.success() && untilPasses(until, last.output(), exec.context, stepId)) {
                ObjectNode output = last.output() != null && last.output().isObject()
                        ? ((ObjectNode) last.output()).deepCopy()
                        : jsons.mapper().createObjectNode().set("result", last.output());
                output.put("attempts", attempt);
                return succeedControl(exec, storedId, stepId, resolved, output, started);
            }
            if (attempt < maxAttempts) {
                sleep(intervalMs);
            }
        }
        String error = last.success() ? "Poll condition was not met" : last.error();
        saveStep(exec.run.getId(), storedId, "failed", maxAttempts, step, last.output(), error, started, Instant.now());
        return fail(exec, storedId, error);
    }

    private StepOutcome runForEach(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode innerSteps = step.path("steps");
        if (!innerSteps.isArray() || innerSteps.isEmpty()) {
            return fail(exec, storedId, "forEach requires a non-empty steps array");
        }
        JsonNode source = step.has("forEach") ? step.get("forEach") : step.get("items");
        JsonNode items = templates.resolve(source, exec.context);
        if (items == null || !items.isArray()) {
            return fail(exec, storedId, "forEach source must resolve to an array");
        }
        if (items.size() * Math.max(1, countSteps(innerSteps)) > properties.getMaxSteps()) {
            return fail(exec, storedId, "forEach exceeds max steps");
        }
        ObjectNode foreachStep = step.deepCopy();
        foreachStep.set("forEach", items);
        if (failOnEmpty(step) && items.isEmpty()) {
            Instant now = Instant.now();
            saveStep(exec.run.getId(), storedId, "failed", 1, foreachStep, items, "Empty result at forEach", now, now);
            return fail(exec, storedId, "Empty result at forEach");
        }
        String alias = step.path("as").asText("item");
        ObjectNode output = existingForEachOutput(exec.run.getId(), storedId, items.size());
        ArrayNode results = (ArrayNode) output.get("results");
        Instant started = Instant.now();
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(foreachStep, null, null, 0));
        boolean parallel = "parallel".equalsIgnoreCase(step.path("mode").asText("serial"));
        output.put("mode", parallel ? "parallel" : "serial");
        if (parallel) {
            return runForEachParallel(exec, foreachStep, storedId, stepId, definition, items, innerSteps, alias, output, started);
        }
        int startIndex = output.path("completed").asInt(0);
        JsonNode previousItem = exec.context.get("item");
        JsonNode previousAlias = exec.context.get(alias);
        JsonNode previousIndex = exec.context.get("index");
        try {
            for (int index = startIndex; index < items.size(); index++) {
                StepOutcome stopped = stopIfRequested(exec, storedId);
                if (stopped != null) {
                    saveStep(exec.run.getId(), storedId, "running", 1, foreachStep, output, null, started, Instant.now());
                    return stopped;
                }
                JsonNode item = items.get(index);
                exec.context.set("item", item);
                exec.context.put("index", index);
                exec.context.set(alias, item);
                ObjectNode iteration = results.size() > index && results.get(index).isObject()
                        ? (ObjectNode) results.get(index)
                        : jsons.mapper().createObjectNode();
                iteration.put("index", index);
                iteration.set("item", item);
                ObjectNode iterationSteps = iteration.has("steps") && iteration.get("steps").isObject()
                        ? (ObjectNode) iteration.get("steps")
                        : iteration.putObject("steps");
                StepOutcome outcome = runSteps(exec, innerSteps, storedId + "[" + index + "]", definition);
                for (JsonNode inner : innerSteps) {
                    String innerId = inner.path("id").asText();
                    if (exec.stepOutputs().has(innerId)) {
                        iterationSteps.set(innerId, exec.stepOutputs().get(innerId));
                    }
                }
                if (outcome != StepOutcome.SUCCEEDED) {
                    saveIteration(results, index, iteration);
                    output.put("completed", index);
                    output.put("count", items.size());
                    saveStep(exec.run.getId(), storedId, outcome == StepOutcome.PAUSED || outcome == StepOutcome.CANCELLED ? "running" : "failed", 1, foreachStep, output,
                            outcome == StepOutcome.FAILED ? exec.run.getError() : null, started, Instant.now());
                    exec.stepOutputs().set(stepId, output);
                    return outcome;
                }
                saveIteration(results, index, iteration);
                output.put("completed", index + 1);
                output.put("count", items.size());
                saveStep(exec.run.getId(), storedId, "running", 1, foreachStep, output, null, started, Instant.now());
                exec.stepOutputs().set(stepId, output);
                exec.context.set("steps", exec.stepOutputs());
                saveContext(exec);
            }
        } finally {
            restoreLocal(exec.context, "item", previousItem);
            restoreLocal(exec.context, alias, previousAlias);
            restoreLocal(exec.context, "index", previousIndex);
        }
        return succeedControl(exec, storedId, stepId, foreachStep, output, started);
    }

    private StepOutcome runForEachParallel(
            Exec exec,
            JsonNode foreachStep,
            String storedId,
            String stepId,
            JsonNode definition,
            JsonNode items,
            JsonNode innerSteps,
            String alias,
            ObjectNode output,
            Instant started) {
        ArrayNode results = (ArrayNode) output.get("results");
        Semaphore limit = new Semaphore(maxConcurrency(foreachStep, Math.max(1, items.size())));
        List<Future<IterationResult>> futures = new ArrayList<>();
        boolean pauseRequested = false;
        for (int index = 0; index < items.size(); index++) {
            JsonNode item = items.get(index);
            String prefix = storedId + "[" + index + "]";
            if (iterationDone(exec.run.getId(), prefix, innerSteps)) {
                saveIteration(results, index, restoredIteration(exec.run.getId(), prefix, innerSteps, item, index));
                continue;
            }
            exec.run = requireRun(exec.run.getId());
            if (exec.run.isCancelRequested() || exec.run.isPauseRequested()) {
                pauseRequested = true;
                break;
            }
            int current = index;
            ObjectNode childContext = exec.context.deepCopy();
            childContext.set("item", item);
            childContext.put("index", current);
            childContext.set(alias, item);
            futures.add(executor.submit(() -> {
                limit.acquireUninterruptibly();
                try {
                    Exec childExec = new Exec(requireRun(exec.run.getId()), exec.workflowId, definition, childContext, exec.resume);
                    childExec.joinChild = true;
                    childContext.path("steps").fieldNames().forEachRemaining(childExec.baselineSteps::add);
                    childExec.compensations = exec.compensations;
                    childExec.workflowStack.clear();
                    childExec.workflowStack.addAll(exec.workflowStack);
                    StepOutcome outcome = runSteps(childExec, innerSteps, prefix, definition);
                    ObjectNode iteration = jsons.mapper().createObjectNode();
                    iteration.put("index", current);
                    iteration.set("item", item);
                    ObjectNode iterationSteps = iteration.putObject("steps");
                    for (JsonNode inner : innerSteps) {
                        String innerId = inner.path("id").asText();
                        if (childContext.path("steps").has(innerId)) {
                            iterationSteps.set(innerId, childContext.path("steps").get(innerId));
                        }
                    }
                    return new IterationResult(current, outcome, iteration, childExec.run.getError());
                } finally {
                    limit.release();
                }
            }));
        }
        String error = null;
        boolean cancelled = requireRun(exec.run.getId()).isCancelRequested();
        StepOutcome combined = cancelled ? StepOutcome.CANCELLED : pauseRequested ? StepOutcome.PAUSED : StepOutcome.SUCCEEDED;
        for (Future<IterationResult> future : futures) {
            try {
                IterationResult result = future.get();
                saveIteration(results, result.index, result.iteration);
                if (result.outcome == StepOutcome.FAILED) {
                    combined = StepOutcome.FAILED;
                    error = result.error;
                } else if (result.outcome == StepOutcome.CANCELLED && combined != StepOutcome.FAILED) {
                    combined = StepOutcome.CANCELLED;
                } else if (result.outcome == StepOutcome.PAUSED && combined != StepOutcome.FAILED && combined != StepOutcome.CANCELLED) {
                    combined = StepOutcome.PAUSED;
                }
            } catch (Exception ex) {
                combined = StepOutcome.FAILED;
                error = ex.getMessage();
            }
        }
        int completed = 0;
        for (int index = 0; index < items.size(); index++) {
            if (iterationDone(exec.run.getId(), storedId + "[" + index + "]", innerSteps)) {
                completed++;
            }
        }
        output.put("completed", completed);
        output.put("count", items.size());
        exec.stepOutputs().set(stepId, output);
        exec.context.set("steps", exec.stepOutputs());
        if (combined == StepOutcome.PAUSED) {
            saveStep(exec.run.getId(), storedId, "running", 1, foreachStep, output, null, started, Instant.now());
            pauseRun(requireRun(exec.run.getId()), storedId, exec.context);
            return StepOutcome.PAUSED;
        }
        if (combined == StepOutcome.CANCELLED) {
            saveStep(exec.run.getId(), storedId, "running", 1, foreachStep, output, null, started, Instant.now());
            cancelRun(requireRun(exec.run.getId()), storedId, exec.context);
            return StepOutcome.CANCELLED;
        }
        if (combined == StepOutcome.FAILED) {
            saveStep(exec.run.getId(), storedId, "failed", 1, foreachStep, output, error, started, Instant.now());
            return fail(exec, storedId, error == null ? "Parallel forEach failed" : error);
        }
        return succeedControl(exec, storedId, stepId, foreachStep, output, started);
    }

    private StepOutcome runConnector(Exec exec, JsonNode step, String storedId, String stepId, JsonNode definition) {
        JsonNode resolvedStep = templates.resolve(step, exec.context);
        audit.record("step.start", "step", storedId, exec.run.getId(), stepDetail(resolvedStep, null, null, 0));
        StepResult last = runResolvedStep(exec.run, definition, resolvedStep, exec.context, storedId);
        if (!last.success()) {
            if (resolvedStep.path("continueOnError").asBoolean(false)) {
                rememberOutput(exec, stepId, last.output());
                return StepOutcome.SUCCEEDED;
            }
            return fail(exec, storedId, last.error());
        }
        rememberOutput(exec, stepId, last.output());
        rememberCompensation(exec, storedId, resolvedStep);
        exec.run = requireRun(exec.run.getId());
        exec.run.setFailedStepId(null);
        saveContext(exec);
        return StepOutcome.SUCCEEDED;
    }

    private StepResult runResolvedStep(RunEntity run, JsonNode definition, JsonNode resolvedStep, ObjectNode context, String storedId) {
        JsonNode resilience = mergeResilience(definition.path("resilience"), resolvedStep.path("resilience"));
        int maxAttempts = retryAttempts(resilience);
        int backoffMs = retryGapMs(resilience);
        double multiplier = resilience.path("backoffMultiplier").asDouble(properties.getDefaultBackoffMultiplier());
        String connectionId = resolvedStep.path("connectionId").asText(null);
        StepResult last = StepResult.fail("Step did not run", null);
        Instant started = Instant.now();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            workers.acquireUninterruptibly();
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
                    last = AssertionGuard.apply(resolvedStep, last, templates);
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
            } finally {
                workers.release();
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
        if ("paginate".equals(type) || "poll".equals(type) || "graphql".equals(type) || "soap".equals(type)) {
            type = "graphql".equals(type) || "soap".equals(type) ? type : connection.getKind();
        }
        JsonNode config = envSecrets.resolve(jsons.read(connection.getConfigJson()));
        if ("rest".equals(type) || "graphql".equals(type) || "soap".equals(type)
                || ("rest".equals(connection.getKind()) && type.isBlank())) {
            if (!"rest".equals(connection.getKind())) {
                return StepResult.fail("REST step requires a rest connection", null);
            }
            return restConnector.execute(config, step);
        }
        if (DB_KINDS.contains(type) || DB_KINDS.contains(connection.getKind())) {
            if (!Set.of("mysql", "sqlserver", "snowflake", "oracle", "h2").contains(connection.getKind())) {
                return StepResult.fail("Database step requires a mysql, sqlserver, snowflake, oracle, or h2 connection", null);
            }
            if (!type.isBlank() && !"database".equals(type) && !type.equals(connection.getKind())) {
                return StepResult.fail("Step type " + type + " does not match connection kind " + connection.getKind(), null);
            }
            return jdbcConnector.execute(connection.getId(), connection.getKind(), config, step);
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
        if (FILE_KINDS.contains(type) || FILE_KINDS.contains(connection.getKind())) {
            return switch (connection.getKind()) {
                case "file" -> fileConnector.execute(config, step);
                case "sftp" -> sftpConnector.execute(config, step);
                case "storage", "blob", "s3" -> storageConnector.execute(config, step);
                default -> StepResult.fail("Unsupported file connection kind: " + connection.getKind(), null);
            };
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
            if (resolved.has("notEquals")) {
                return !value.asText("").equals(resolved.path("notEquals").asText());
            }
            if (resolved.path("truthy").asBoolean(false)) {
                return !value.isNull() && !value.asText("").isBlank() && !"false".equalsIgnoreCase(value.asText());
            }
            if (resolved.path("exists").asBoolean(false)) {
                return !missing(value);
            }
        }
        return resolved.asBoolean(false) || (!resolved.isNull() && !resolved.asText("").isBlank());
    }

    private boolean untilPasses(JsonNode until, JsonNode output, ObjectNode context, String stepId) {
        ObjectNode probe = context.deepCopy();
        ObjectNode steps = probe.has("steps") && probe.get("steps").isObject()
                ? (ObjectNode) probe.get("steps")
                : probe.putObject("steps");
        steps.set(stepId, output == null ? jsons.mapper().nullNode() : output);
        probe.set("poll", output == null ? jsons.mapper().nullNode() : output);
        if (until.isObject() && until.has("path")) {
            String path = until.path("path").asText().replace("{{", "").replace("}}", "").trim();
            JsonNode value = path.startsWith("steps.") || path.startsWith("input.") || path.startsWith("poll.")
                    ? templates.lookup(path, probe)
                    : templates.lookup(path, output);
            ObjectNode local = until.deepCopy();
            if (local.has("equals")) {
                return value.asText("").equals(local.path("equals").asText());
            }
            if (local.path("truthy").asBoolean(false)) {
                return !missing(value) && !value.asText("").isBlank() && !"false".equalsIgnoreCase(value.asText());
            }
        }
        return conditionPasses(until, probe);
    }

    private JsonNode resolveSwitchValue(JsonNode on, JsonNode context) {
        if (on == null || on.isNull() || on.isMissingNode()) {
            return jsons.mapper().nullNode();
        }
        if (on.isTextual() && !on.asText().contains("{{")) {
            return templates.lookup(on.asText().trim(), context);
        }
        return templates.resolve(on, context);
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

    private int retryAttempts(JsonNode resilience) {
        if (resilience.has("maxAttempts")) {
            return Math.max(1, resilience.path("maxAttempts").asInt(properties.getDefaultMaxAttempts()));
        }
        if (resilience.has("maxTries")) {
            return Math.max(1, resilience.path("maxTries").asInt(properties.getDefaultMaxAttempts()));
        }
        if (resilience.has("tries")) {
            return Math.max(1, resilience.path("tries").asInt(properties.getDefaultMaxAttempts()));
        }
        return Math.max(1, properties.getDefaultMaxAttempts());
    }

    private int retryGapMs(JsonNode resilience) {
        if (resilience.has("backoffMs")) {
            return Math.max(0, resilience.path("backoffMs").asInt(properties.getDefaultBackoffMs()));
        }
        if (resilience.has("retryGapMs")) {
            return Math.max(0, resilience.path("retryGapMs").asInt(properties.getDefaultBackoffMs()));
        }
        if (resilience.has("gapMs")) {
            return Math.max(0, resilience.path("gapMs").asInt(properties.getDefaultBackoffMs()));
        }
        if (resilience.has("retryGapSeconds")) {
            return Math.max(0, (int) Math.round(resilience.path("retryGapSeconds").asDouble() * 1000));
        }
        if (resilience.has("backoffSeconds")) {
            return Math.max(0, (int) Math.round(resilience.path("backoffSeconds").asDouble() * 1000));
        }
        return Math.max(0, properties.getDefaultBackoffMs());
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
        synchronized (persistLock) {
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
    }

    private void pauseRun(RunEntity run, String stepId, ObjectNode context) {
        synchronized (persistLock) {
            RunEntity latest = runs.findById(run.getId()).orElse(run);
            if ("cancelled".equals(latest.getStatus()) || latest.isCancelRequested()) {
                cancelRun(latest, stepId, context);
                return;
            }
            run.setStatus("paused");
            run.setPauseRequested(false);
            run.setCurrentStepId(stepId);
            run.setContextJson(jsons.write(context));
            run.setFinishedAt(null);
            runs.save(run);
        }
        audit.record("run.paused", "run", run.getId(), run.getId(), Map.of("stepId", String.valueOf(stepId)));
    }

    private StepOutcome stopIfRequested(Exec exec, String storedId) {
        exec.run = requireRun(exec.run.getId());
        if (exec.run.isCancelRequested()) {
            cancelRun(exec.run, storedId, exec.context);
            return StepOutcome.CANCELLED;
        }
        if (exec.run.isPauseRequested()) {
            pauseRun(exec.run, storedId, exec.context);
            return StepOutcome.PAUSED;
        }
        return null;
    }

    private void cancelRun(RunEntity run, String stepId, ObjectNode context) {
        synchronized (persistLock) {
            run.setStatus("cancelled");
            run.setCancelRequested(false);
            run.setPauseRequested(false);
            run.setCurrentStepId(stepId);
            if (context != null) {
                run.setContextJson(jsons.write(context));
            }
            run.setError("Run cancelled");
            run.setFinishedAt(Instant.now());
            runs.save(run);
        }
        audit.record("run.cancelled", "run", run.getId(), run.getId(), Map.of("stepId", String.valueOf(stepId)));
    }

    private void saveRun(RunEntity run) {
        synchronized (persistLock) {
            RunEntity latest = runs.findById(run.getId()).orElse(run);
            if ("cancelled".equals(latest.getStatus())) {
                run.setStatus("cancelled");
                run.setCancelRequested(false);
                run.setError(latest.getError());
                run.setFinishedAt(latest.getFinishedAt());
            }
            run.setPauseRequested(latest.isPauseRequested());
            run.setCancelRequested(latest.isCancelRequested() || run.isCancelRequested());
            runs.save(run);
        }
    }

    private void failRun(RunEntity run, JsonNode definition, String stepId, String error, List<Compensation> compensations) {
        if (!Boolean.TRUE.equals(compensating.get())) {
            compensate(run, definition, compensations);
            run = requireRun(run.getId());
        }
        run.setStatus("failed");
        run.setFailedStepId(stepId);
        run.setError(error);
        run.setFinishedAt(Instant.now());
        saveRun(run);
        audit.record("run.fail", "run", run.getId(), run.getId(), Map.of("stepId", String.valueOf(stepId), "error", String.valueOf(error)));
    }

    private void compensate(RunEntity run, JsonNode definition, List<Compensation> compensations) {
        compensating.set(true);
        try {
            ObjectNode context = (ObjectNode) jsons.read(run.getContextJson());
            for (int i = compensations.size() - 1; i >= 0; i--) {
                Compensation item = compensations.get(i);
                JsonNode resolved = templates.resolve(item.step, context);
                audit.record("step.compensate", "step", item.storedId, run.getId(), stepDetail(resolved, null, null, 0));
                StepResult result = runResolvedStep(run, definition, resolved, context, item.storedId + ".compensate");
                RunStepEntity original = findStep(run.getId(), item.storedId);
                if (original != null) {
                    original.setStatus("compensated");
                    synchronized (persistLock) {
                        runSteps.save(original);
                    }
                }
                if (!result.success()) {
                    audit.record("step.compensate.fail", "step", item.storedId, run.getId(), stepDetail(resolved, result.output(), result.error(), 1));
                }
            }
            JsonNode workflowCompensate = definition == null ? null : definition.get("compensate");
            if (workflowCompensate != null && workflowCompensate.isArray()) {
                int index = 0;
                for (JsonNode step : workflowCompensate) {
                    JsonNode resolved = templates.resolve(step, context);
                    runResolvedStep(run, definition, resolved, context, "workflow.compensate." + index++);
                }
            }
        } finally {
            compensating.set(false);
        }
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
        view.put("cancelRequested", run.isCancelRequested());
        view.put("idempotencyKey", run.getIdempotencyKey());
        view.put("error", redactor.redactText(run.getError()));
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
            item.put("error", redactor.redactText(step.getError()));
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

    private StepOutcome skip(Exec exec, String storedId, String stepId, JsonNode step) {
        Instant now = Instant.now();
        ObjectNode empty = jsons.mapper().createObjectNode();
        saveStep(exec.run.getId(), storedId, "skipped", 0, step, empty, null, now, now);
        audit.record("step.skip", "step", storedId, exec.run.getId(), stepDetail(step, empty, null, 0));
        rememberOutput(exec, stepId, empty);
        return StepOutcome.SKIPPED;
    }

    private StepOutcome succeedControl(Exec exec, String storedId, String stepId, JsonNode step, JsonNode output, Instant started) {
        Instant finished = Instant.now();
        saveStep(exec.run.getId(), storedId, "succeeded", 1, step, output, null, started, finished);
        rememberOutput(exec, stepId, output);
        rememberCompensation(exec, storedId, step);
        exec.run = requireRun(exec.run.getId());
        exec.run.setFailedStepId(null);
        saveContext(exec);
        audit.record("step.succeed", "step", storedId, exec.run.getId(), stepDetail(step, output, null, 1));
        return StepOutcome.SUCCEEDED;
    }

    private StepOutcome fail(Exec exec, String storedId, String error) {
        exec.run = requireRun(exec.run.getId());
        if (exec.joinChild || exec.inTry) {
            exec.run.setError(error);
            exec.run.setFailedStepId(storedId);
            saveContext(exec);
            return StepOutcome.FAILED;
        }
        synchronized (failLock) {
            exec.run = requireRun(exec.run.getId());
            if ("failed".equals(exec.run.getStatus())) {
                return StepOutcome.FAILED;
            }
            exec.run.setContextJson(jsons.write(exec.context));
            failRun(exec.run, exec.definition, storedId, error, exec.compensations);
        }
        exec.run = requireRun(exec.run.getId());
        return StepOutcome.FAILED;
    }

    private void saveContext(Exec exec) {
        synchronized (persistLock) {
            RunEntity latest = runs.findById(exec.run.getId()).orElse(exec.run);
            if (exec.joinChild) {
                ObjectNode stored = (ObjectNode) jsons.read(latest.getContextJson());
                if (!stored.has("steps") || !stored.get("steps").isObject()) {
                    stored.set("steps", jsons.mapper().createObjectNode());
                }
                ObjectNode steps = (ObjectNode) stored.get("steps");
                exec.stepOutputs().fields().forEachRemaining(entry -> {
                    if (!exec.baselineSteps.contains(entry.getKey())) {
                        steps.set(entry.getKey(), entry.getValue());
                    }
                });
                latest.setContextJson(jsons.write(stored));
            } else {
                latest.setContextJson(jsons.write(exec.context));
            }
            latest.setPauseRequested(latest.isPauseRequested() || exec.run.isPauseRequested());
            latest.setCancelRequested(latest.isCancelRequested() || exec.run.isCancelRequested());
            if (exec.run.getCurrentStepId() != null) {
                latest.setCurrentStepId(exec.run.getCurrentStepId());
            }
            if (exec.run.getFailedStepId() != null) {
                latest.setFailedStepId(exec.run.getFailedStepId());
            }
            if (exec.run.getError() != null) {
                latest.setError(exec.run.getError());
            }
            runs.save(latest);
            exec.run = latest;
        }
    }

    private void rememberOutput(Exec exec, String stepId, JsonNode output) {
        exec.stepOutputs().set(stepId, output == null ? jsons.mapper().nullNode() : output);
        exec.context.set("steps", exec.stepOutputs());
    }

    private void rememberCompensation(Exec exec, String storedId, JsonNode step) {
        if (Boolean.TRUE.equals(compensating.get())) {
            return;
        }
        JsonNode compensate = step.get("compensate");
        if (compensate != null && compensate.isObject()) {
            exec.compensations.add(new Compensation(storedId, compensate));
        }
    }

    private void restoreOutput(Exec exec, String stepId, RunStepEntity existing) {
        if (existing.getOutputJson() != null) {
            rememberOutput(exec, stepId, jsons.read(existing.getOutputJson()));
        }
        if ("succeeded".equals(existing.getStatus()) && existing.getInputJson() != null) {
            rememberCompensation(exec, existing.getStepId(), jsons.read(existing.getInputJson()));
        }
    }

    private ObjectNode branchOutput(Exec exec, JsonNode branchSteps, String branch) {
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("branch", branch);
        ObjectNode steps = output.putObject("steps");
        if (branchSteps != null && branchSteps.isArray()) {
            for (JsonNode child : branchSteps) {
                String childId = child.path("id").asText();
                if (exec.stepOutputs().has(childId)) {
                    steps.set(childId, exec.stepOutputs().get(childId));
                }
            }
        }
        return output;
    }

    private ObjectNode existingForEachOutput(String runId, String stepId, int count) {
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("count", count);
        output.put("completed", 0);
        output.putArray("results");
        RunStepEntity existing = findStep(runId, stepId);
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

    private RunStepEntity findStep(String runId, String stepId) {
        synchronized (persistLock) {
            return runSteps.findByRunIdAndStepId(runId, stepId).orElse(null);
        }
    }

    private boolean done(String status) {
        return "succeeded".equals(status) || "skipped".equals(status);
    }

    private String storedId(String prefix, String stepId) {
        return prefix == null || prefix.isBlank() ? stepId : prefix + "." + stepId;
    }

    private String stepType(JsonNode step) {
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

    private int maxConcurrency(JsonNode node, int childCount) {
        int configured = node.path("maxConcurrency").asInt(node.path("threads").asInt(Math.max(1, childCount)));
        return Math.max(1, configured);
    }

    private ObjectNode serialOutput(Exec exec, JsonNode children) {
        ObjectNode output = jsons.mapper().createObjectNode();
        output.put("mode", "serial");
        ObjectNode steps = output.putObject("steps");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                String childId = child.path("id").asText();
                if (exec.stepOutputs().has(childId)) {
                    steps.set(childId, exec.stepOutputs().get(childId));
                }
            }
        }
        return output;
    }

    private void mergeChildOutputs(Exec exec, ChildResult result) {
        JsonNode output = result.output == null ? jsons.mapper().nullNode() : result.output;
        exec.stepOutputs().set(result.stepId, output);
        JsonNode childSteps = result.context.path("steps");
        if (childSteps.isObject()) {
            childSteps.fields().forEachRemaining(entry -> {
                if (!exec.stepOutputs().has(entry.getKey())) {
                    exec.stepOutputs().set(entry.getKey(), entry.getValue());
                }
            });
        }
    }

    private boolean iterationDone(String runId, String prefix, JsonNode innerSteps) {
        for (JsonNode inner : innerSteps) {
            RunStepEntity existing = findStep(runId, storedId(prefix, inner.path("id").asText()));
            if (existing == null || !done(existing.getStatus())) {
                return false;
            }
        }
        return innerSteps.isArray() && !innerSteps.isEmpty();
    }

    private ObjectNode restoredIteration(String runId, String prefix, JsonNode innerSteps, JsonNode item, int index) {
        ObjectNode iteration = jsons.mapper().createObjectNode();
        iteration.put("index", index);
        iteration.set("item", item);
        ObjectNode steps = iteration.putObject("steps");
        for (JsonNode inner : innerSteps) {
            String innerId = inner.path("id").asText();
            RunStepEntity existing = findStep(runId, storedId(prefix, innerId));
            if (existing != null && existing.getOutputJson() != null) {
                steps.set(innerId, jsons.read(existing.getOutputJson()));
            }
        }
        return iteration;
    }

    private int countSteps(JsonNode steps) {
        if (steps == null || !steps.isArray()) {
            return 0;
        }
        int count = 0;
        for (JsonNode step : steps) {
            count++;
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
        }
        return count;
    }

    private boolean failOnEmpty(JsonNode step) {
        JsonNode rule = step.get("failOnEmpty");
        return rule != null && !rule.isNull() && !rule.isMissingNode() && !(rule.isBoolean() && !rule.asBoolean());
    }

    private boolean missing(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode();
    }

    private void restoreLocal(ObjectNode context, String key, JsonNode previous) {
        if (previous == null) {
            context.remove(key);
        } else {
            context.set(key, previous);
        }
    }

    private enum StepOutcome { SUCCEEDED, SKIPPED, PAUSED, FAILED, CANCELLED }

    private static final class Exec {
        private RunEntity run;
        private final String workflowId;
        private final JsonNode definition;
        private final ObjectNode context;
        private final boolean resume;
        private boolean joinChild;
        private boolean inTry;
        private long deadlineMs;
        private final Set<String> baselineSteps = ConcurrentHashMap.newKeySet();
        private final List<String> workflowStack = new ArrayList<>();
        private List<Compensation> compensations = Collections.synchronizedList(new ArrayList<>());

        private Exec(RunEntity run, String workflowId, JsonNode definition, ObjectNode context, boolean resume) {
            this.run = run;
            this.workflowId = workflowId;
            this.definition = definition;
            this.context = context;
            this.resume = resume;
            this.workflowStack.add(workflowId);
        }

        private ObjectNode stepOutputs() {
            if (!context.has("steps") || !context.get("steps").isObject()) {
                context.set("steps", context.objectNode());
            }
            return (ObjectNode) context.get("steps");
        }
    }

    private record Compensation(String storedId, JsonNode step) {}

    private record ChildResult(String stepId, StepOutcome outcome, JsonNode output, String error, ObjectNode context) {}

    private record IterationResult(int index, StepOutcome outcome, ObjectNode iteration, String error) {}
}
