package com.chainline.store;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

@Entity
@Table(
        name = "runs",
        uniqueConstraints = @UniqueConstraint(name = "uk_runs_workflow_idempotency", columnNames = {"workflowId", "idempotencyKey"}))
public class RunEntity {
    @Id
    private String id;

    @Column(nullable = false)
    private String workflowId;

    @Column(nullable = false)
    private String status;

    @Lob
    private String inputJson;

    @Lob
    private String contextJson;

    private String currentStepId;
    private String failedStepId;
    private int attempt;

    private String idempotencyKey;

    @Lob
    private String error;

    private Boolean pauseRequested = false;
    private Boolean cancelRequested = false;

    @Column(nullable = false)
    private Instant startedAt;

    private Instant finishedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getWorkflowId() {
        return workflowId;
    }

    public void setWorkflowId(String workflowId) {
        this.workflowId = workflowId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getInputJson() {
        return inputJson;
    }

    public void setInputJson(String inputJson) {
        this.inputJson = inputJson;
    }

    public String getContextJson() {
        return contextJson;
    }

    public void setContextJson(String contextJson) {
        this.contextJson = contextJson;
    }

    public String getCurrentStepId() {
        return currentStepId;
    }

    public void setCurrentStepId(String currentStepId) {
        this.currentStepId = currentStepId;
    }

    public String getFailedStepId() {
        return failedStepId;
    }

    public void setFailedStepId(String failedStepId) {
        this.failedStepId = failedStepId;
    }

    public int getAttempt() {
        return attempt;
    }

    public void setAttempt(int attempt) {
        this.attempt = attempt;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public boolean isPauseRequested() {
        return Boolean.TRUE.equals(pauseRequested);
    }

    public void setPauseRequested(boolean pauseRequested) {
        this.pauseRequested = pauseRequested;
    }

    public boolean isCancelRequested() {
        return Boolean.TRUE.equals(cancelRequested);
    }

    public void setCancelRequested(boolean cancelRequested) {
        this.cancelRequested = cancelRequested;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }
}
