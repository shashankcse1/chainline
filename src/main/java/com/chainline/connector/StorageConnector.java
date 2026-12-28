package com.chainline.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Locale;
import org.springframework.stereotype.Component;

@Component
public class StorageConnector {
    private final RestConnector restConnector;
    private final ObjectMapper mapper;

    public StorageConnector(RestConnector restConnector, ObjectMapper mapper) {
        this.restConnector = restConnector;
        this.mapper = mapper;
    }

    public StepResult execute(JsonNode config, JsonNode step) {
        String operation = step.path("operation").asText("read").toLowerCase(Locale.ROOT);
        ObjectNode request = mapper.createObjectNode();
        request.put("path", step.path("path").asText("/"));
        request.put("timeoutMs", step.path("timeoutMs").asInt(config.path("timeoutMs").asInt(15000)));
        return switch (operation) {
            case "read", "download" -> {
                request.put("method", "GET");
                request.put("download", true);
                yield restConnector.execute(config, request);
            }
            case "write", "upload" -> {
                request.put("method", "PUT");
                if (step.has("content")) {
                    request.set("body", step.get("content"));
                } else if (step.has("base64")) {
                    request.put("body", step.path("base64").asText());
                    request.put("contentType", "application/octet-stream");
                }
                yield restConnector.execute(config, request);
            }
            case "delete" -> {
                request.put("method", "DELETE");
                yield restConnector.execute(config, request);
            }
            case "list" -> {
                request.put("method", "GET");
                yield restConnector.execute(config, request);
            }
            default -> StepResult.fail("Unsupported storage operation: " + operation, null);
        };
    }

    public StepResult test(JsonNode config) {
        return restConnector.test(config);
    }
}
