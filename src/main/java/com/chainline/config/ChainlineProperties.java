package com.chainline.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "chainline")
public class ChainlineProperties {
    private String configDir = "./config";
    private int maxSteps = 50;
    private int maxPayloadBytes = 1_048_576;
    private int defaultTimeoutMs = 15_000;
    private int defaultMaxAttempts = 3;
    private int defaultBackoffMs = 400;
    private double defaultBackoffMultiplier = 2.0;
    private int circuitFailureThreshold = 5;
    private int circuitResetMs = 30_000;
    private boolean schedulerEnabled = true;
    private int threadPoolSize = 32;
    private boolean apiAuthEnabled = true;
    private String apiKey = "";

    public String getConfigDir() {
        return configDir;
    }

    public void setConfigDir(String configDir) {
        this.configDir = configDir;
    }

    public int getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(int maxSteps) {
        this.maxSteps = maxSteps;
    }

    public int getMaxPayloadBytes() {
        return maxPayloadBytes;
    }

    public void setMaxPayloadBytes(int maxPayloadBytes) {
        this.maxPayloadBytes = maxPayloadBytes;
    }

    public int getDefaultTimeoutMs() {
        return defaultTimeoutMs;
    }

    public void setDefaultTimeoutMs(int defaultTimeoutMs) {
        this.defaultTimeoutMs = defaultTimeoutMs;
    }

    public int getDefaultMaxAttempts() {
        return defaultMaxAttempts;
    }

    public void setDefaultMaxAttempts(int defaultMaxAttempts) {
        this.defaultMaxAttempts = defaultMaxAttempts;
    }

    public int getDefaultBackoffMs() {
        return defaultBackoffMs;
    }

    public void setDefaultBackoffMs(int defaultBackoffMs) {
        this.defaultBackoffMs = defaultBackoffMs;
    }

    public double getDefaultBackoffMultiplier() {
        return defaultBackoffMultiplier;
    }

    public void setDefaultBackoffMultiplier(double defaultBackoffMultiplier) {
        this.defaultBackoffMultiplier = defaultBackoffMultiplier;
    }

    public int getCircuitFailureThreshold() {
        return circuitFailureThreshold;
    }

    public void setCircuitFailureThreshold(int circuitFailureThreshold) {
        this.circuitFailureThreshold = circuitFailureThreshold;
    }

    public int getCircuitResetMs() {
        return circuitResetMs;
    }

    public void setCircuitResetMs(int circuitResetMs) {
        this.circuitResetMs = circuitResetMs;
    }

    public boolean isSchedulerEnabled() {
        return schedulerEnabled;
    }

    public void setSchedulerEnabled(boolean schedulerEnabled) {
        this.schedulerEnabled = schedulerEnabled;
    }

    public int getThreadPoolSize() {
        return threadPoolSize;
    }

    public void setThreadPoolSize(int threadPoolSize) {
        this.threadPoolSize = threadPoolSize;
    }

    public boolean isApiAuthEnabled() {
        return apiAuthEnabled;
    }

    public void setApiAuthEnabled(boolean apiAuthEnabled) {
        this.apiAuthEnabled = apiAuthEnabled;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }
}
