package com.chainline.api;

import com.fasterxml.jackson.databind.JsonNode;

public class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    private final boolean retryable;
    private final JsonNode details;

    public ApiException(int status, String message) {
        this(status, defaultCode(status), message, status == 503, null);
    }

    public ApiException(int status, String code, String message, boolean retryable, JsonNode details) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
        this.details = details;
    }

    public int getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public JsonNode getDetails() {
        return details;
    }

    private static String defaultCode(int status) {
        return switch (status) {
            case 400 -> "INVALID_REQUEST";
            case 401 -> "UNAUTHENTICATED";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 503 -> "UNAVAILABLE";
            default -> "REQUEST_FAILED";
        };
    }
}
