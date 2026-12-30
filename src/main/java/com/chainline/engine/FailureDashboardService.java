package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.domain.Jsons;
import com.chainline.domain.SecretRedactor;
import com.chainline.store.RunEntity;
import com.chainline.store.RunRepository;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class FailureDashboardService {
    private final RunRepository runs;
    private final Jsons jsons;
    private final SecretRedactor redactor;

    public FailureDashboardService(RunRepository runs, Jsons jsons, SecretRedactor redactor) {
        this.runs = runs;
        this.jsons = jsons;
        this.redactor = redactor;
    }

    public ObjectNode daily(Integer days, String zone) {
        int window = days == null ? 14 : days;
        if (window < 1 || window > 90) {
            throw new ApiException(400, "days must be between 1 and 90");
        }
        ZoneId zoneId = parseZone(zone);
        LocalDate today = LocalDate.now(zoneId);
        LocalDate start = today.minusDays(window - 1L);

        Map<LocalDate, DayBucket> buckets = new LinkedHashMap<>();
        for (LocalDate date = start; !date.isAfter(today); date = date.plusDays(1)) {
            buckets.put(date, new DayBucket());
        }

        Map<String, ReasonBucket> totals = new LinkedHashMap<>();
        int failureCount = 0;
        for (RunEntity run : runs.findByStatusOrderByStartedAtDesc("failed")) {
            Instant when = run.getFinishedAt() != null ? run.getFinishedAt() : run.getStartedAt();
            if (when == null) {
                continue;
            }
            LocalDate date = when.atZone(zoneId).toLocalDate();
            DayBucket day = buckets.get(date);
            if (day == null) {
                continue;
            }
            String reason = reasonOf(run);
            String step = blankToUnknown(run.getFailedStepId());
            String workflowId = run.getWorkflowId() == null ? "unknown" : run.getWorkflowId();
            day.add(reason, step, workflowId, run.getId());
            totals.computeIfAbsent(key(reason, step, workflowId), ignored -> new ReasonBucket(reason, step, workflowId))
                    .add(run.getId());
            failureCount++;
        }

        ObjectNode root = jsons.mapper().createObjectNode();
        root.put("zone", zoneId.getId());
        root.put("days", window);
        root.put("from", start.toString());
        root.put("to", today.toString());
        root.put("failures", failureCount);
        root.set("reasons", reasonArray(totals));
        ArrayNode dayNodes = root.putArray("daily");
        buckets.forEach((date, bucket) -> {
            ObjectNode day = dayNodes.addObject();
            day.put("date", date.toString());
            day.put("failures", bucket.count);
            day.set("reasons", reasonArray(bucket.reasons));
        });
        return root;
    }

    private ArrayNode reasonArray(Map<String, ReasonBucket> reasons) {
        ArrayNode array = jsons.mapper().createArrayNode();
        reasons.values().stream()
                .sorted(Comparator.comparingInt((ReasonBucket bucket) -> bucket.count).reversed()
                        .thenComparing(bucket -> bucket.reason)
                        .thenComparing(bucket -> bucket.workflowId))
                .forEach(bucket -> {
                    ObjectNode node = array.addObject();
                    node.put("reason", bucket.reason);
                    node.put("failedStepId", bucket.failedStepId);
                    node.put("workflowId", bucket.workflowId);
                    node.put("count", bucket.count);
                    ArrayNode runIds = node.putArray("runIds");
                    bucket.runIds.stream().limit(5).forEach(runIds::add);
                });
        return array;
    }

    private String reasonOf(RunEntity run) {
        String error = redactor.redactText(run.getError());
        if (error == null || error.isBlank()) {
            return "No error text was stored";
        }
        return error;
    }

    private static String blankToUnknown(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }

    private static String key(String reason, String step, String workflowId) {
        return workflowId + "\n" + step + "\n" + reason;
    }

    private static ZoneId parseZone(String zone) {
        if (zone == null || zone.isBlank()) {
            return ZoneId.of("UTC");
        }
        try {
            return ZoneId.of(zone);
        } catch (DateTimeException ex) {
            throw new ApiException(400, "zone must be a valid time zone");
        }
    }

    private static final class DayBucket {
        private int count;
        private final Map<String, ReasonBucket> reasons = new LinkedHashMap<>();

        private void add(String reason, String step, String workflowId, String runId) {
            count++;
            reasons.computeIfAbsent(key(reason, step, workflowId), ignored -> new ReasonBucket(reason, step, workflowId))
                    .add(runId);
        }
    }

    private static final class ReasonBucket {
        private final String reason;
        private final String failedStepId;
        private final String workflowId;
        private int count;
        private final List<String> runIds = new ArrayList<>();

        private ReasonBucket(String reason, String failedStepId, String workflowId) {
            this.reason = reason;
            this.failedStepId = failedStepId;
            this.workflowId = workflowId;
        }

        private void add(String runId) {
            count++;
            runIds.add(runId);
        }
    }
}
