package com.chainline.connector;

import com.chainline.config.ChainlineProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class RestConnector {
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private final ObjectMapper mapper;
    private final ChainlineProperties properties;
    private final HttpClient httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();

    public RestConnector(ObjectMapper mapper, ChainlineProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    public StepResult execute(JsonNode connectionConfig, JsonNode step) {
        try {
            String method = text(step, "method", "GET").toUpperCase(Locale.ROOT);
            if (!METHODS.contains(method)) {
                return StepResult.fail("Unsupported HTTP method: " + method, null);
            }
            String baseUrl = required(connectionConfig, "baseUrl");
            URI base = URI.create(baseUrl);
            if (!"http".equalsIgnoreCase(base.getScheme()) && !"https".equalsIgnoreCase(base.getScheme())) {
                return StepResult.fail("REST baseUrl must use http or https", null);
            }

            Map<String, String> query = stringMap(connectionConfig.get("defaultQuery"));
            query.putAll(stringMap(step.get("query")));
            Map<String, String> headers = stringMap(connectionConfig.get("defaultHeaders"));
            headers.putAll(stringMap(step.get("headers")));
            applyAuth(connectionConfig.path("auth"), headers, query);

            String path = text(step, "path", "/");
            URI uri = buildUri(baseUrl, path, query);
            int timeoutMs = step.path("timeoutMs").asInt(connectionConfig.path("timeoutMs").asInt(properties.getDefaultTimeoutMs()));

            HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(timeoutMs));
            headers.forEach(builder::header);

            JsonNode bodyNode = step.get("body");
            boolean hasBody = bodyNode != null && !bodyNode.isNull() && !Set.of("GET", "HEAD").contains(method);
            if (hasBody) {
                String contentType = text(step, "contentType", headers.getOrDefault("Content-Type", "application/json"));
                if (!headers.containsKey("Content-Type") && !headers.containsKey("content-type")) {
                    builder.header("Content-Type", contentType);
                }
                String body = bodyNode.isTextual() ? bodyNode.asText() : mapper.writeValueAsString(bodyNode);
                builder.method(method, HttpRequest.BodyPublishers.ofString(body));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            ObjectNode output = mapper.createObjectNode();
            output.put("status", response.statusCode());
            ObjectNode responseHeaders = output.putObject("headers");
            response.headers().map().forEach((key, values) -> responseHeaders.put(key, String.join(",", values)));
            output.set("body", parseBody(response.body()));

            boolean ok = response.statusCode() >= 200 && response.statusCode() < 300;
            if (!ok && !step.path("acceptErrorStatus").asBoolean(false)) {
                return StepResult.fail("HTTP " + response.statusCode(), output);
            }
            return StepResult.ok(output);
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), null);
        }
    }

    public StepResult test(JsonNode connectionConfig) {
        ObjectNode step = mapper.createObjectNode();
        step.put("method", "GET");
        step.put("path", connectionConfig.path("healthPath").asText("/"));
        step.put("acceptErrorStatus", true);
        return execute(connectionConfig, step);
    }

    private void applyAuth(JsonNode auth, Map<String, String> headers, Map<String, String> query) throws Exception {
        if (auth == null || auth.isMissingNode() || auth.isNull()) {
            return;
        }
        String type = auth.path("type").asText("none");
        switch (type) {
            case "none" -> {
            }
            case "basic" -> {
                String raw = auth.path("username").asText("") + ":" + auth.path("password").asText("");
                headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
            }
            case "bearer" -> headers.put("Authorization", "Bearer " + auth.path("token").asText(""));
            case "apiKey" -> {
                String name = auth.path("name").asText("X-API-Key");
                String value = auth.path("value").asText(auth.path("apiKey").asText(""));
                if ("query".equalsIgnoreCase(auth.path("in").asText("header"))) {
                    query.put(name, value);
                } else {
                    headers.put(name, value);
                }
            }
            case "custom" -> stringMap(auth.get("headers")).forEach(headers::put);
            case "oauth2ClientCredentials" -> headers.put("Authorization", "Bearer " + oauthToken(auth));
            default -> throw new IllegalArgumentException("Unsupported REST auth type: " + type);
        }
    }

    private String oauthToken(JsonNode auth) throws Exception {
        String cacheKey = auth.path("tokenUrl").asText() + "|" + auth.path("clientId").asText();
        CachedToken cached = tokens.get(cacheKey);
        if (cached != null && cached.expiresAt > System.currentTimeMillis() + 5_000) {
            return cached.token;
        }
        String form = "grant_type=client_credentials"
                + "&client_id=" + enc(auth.path("clientId").asText(""))
                + "&client_secret=" + enc(auth.path("clientSecret").asText(""));
        if (auth.hasNonNull("scope")) {
            form += "&scope=" + enc(auth.path("scope").asText());
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(required(auth, "tokenUrl")))
                .timeout(Duration.ofMillis(properties.getDefaultTimeoutMs()))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("OAuth token request failed with HTTP " + response.statusCode());
        }
        JsonNode body = mapper.readTree(response.body());
        String token = body.path("access_token").asText(null);
        if (token == null) {
            throw new IllegalStateException("OAuth token response did not include access_token");
        }
        long expiresIn = body.path("expires_in").asLong(300);
        tokens.put(cacheKey, new CachedToken(token, System.currentTimeMillis() + expiresIn * 1000));
        return token;
    }

    private URI buildUri(String baseUrl, String path, Map<String, String> query) {
        String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        StringBuilder uri = new StringBuilder(normalizedBase).append(normalizedPath);
        if (!query.isEmpty()) {
            uri.append(normalizedPath.contains("?") ? "&" : "?");
            boolean first = true;
            for (Map.Entry<String, String> entry : query.entrySet()) {
                if (!first) {
                    uri.append("&");
                }
                first = false;
                uri.append(enc(entry.getKey())).append("=").append(enc(entry.getValue()));
            }
        }
        return URI.create(uri.toString());
    }

    private JsonNode parseBody(String body) {
        if (body == null || body.isBlank()) {
            return mapper.nullNode();
        }
        try {
            return mapper.readTree(body);
        } catch (Exception ignored) {
            return mapper.getNodeFactory().textNode(body);
        }
    }

    private Map<String, String> stringMap(JsonNode node) {
        Map<String, String> map = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return map;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode value = entry.getValue();
            map.put(entry.getKey(), value == null || value.isNull() ? "" : value.isValueNode() ? value.asText() : value.toString());
        }
        return map;
    }

    private String required(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + field);
        }
        return value;
    }

    private String text(JsonNode node, String field, String fallback) {
        String value = node.path(field).asText(null);
        return value == null || value.isBlank() ? fallback : value;
    }

    private String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record CachedToken(String token, long expiresAt) {}
}
