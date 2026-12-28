package com.chainline.connector;

import com.chainline.config.ChainlineProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.FileInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.stereotype.Component;

@Component
public class RestConnector {
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private final ObjectMapper mapper;
    private final ChainlineProperties properties;
    private final HttpClient httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, CachedToken> tokens = new ConcurrentHashMap<>();
    private final Map<String, HttpClient> clients = new ConcurrentHashMap<>();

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
            OutboundGuard.check(base);

            Map<String, String> query = stringMap(connectionConfig.get("defaultQuery"));
            query.putAll(stringMap(step.get("query")));
            Map<String, String> headers = stringMap(connectionConfig.get("defaultHeaders"));
            headers.putAll(stringMap(step.get("headers")));
            applyAuth(connectionConfig.path("auth"), headers, query);

            String path = text(step, "path", "/");
            URI uri = buildUri(baseUrl, path, query);
            OutboundGuard.check(uri);
            int timeoutMs = step.path("timeoutMs").asInt(connectionConfig.path("timeoutMs").asInt(properties.getDefaultTimeoutMs()));

            HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(timeoutMs));
            JsonNode bodyNode = step.get("body");
            if ("graphql".equalsIgnoreCase(step.path("type").asText()) && (bodyNode == null || bodyNode.isNull() || bodyNode.isMissingNode())) {
                ObjectNode graphql = mapper.createObjectNode();
                graphql.put("query", step.path("graphql").asText(step.path("statement").asText("")));
                if (step.has("variables")) {
                    graphql.set("variables", step.get("variables"));
                }
                bodyNode = graphql;
                method = "POST";
            }
            if ("soap".equalsIgnoreCase(step.path("type").asText())) {
                method = method.equals("GET") ? "POST" : method;
                headers.putIfAbsent("Content-Type", step.path("contentType").asText("text/xml; charset=utf-8"));
                if (step.hasNonNull("soapAction")) {
                    headers.putIfAbsent("SOAPAction", step.path("soapAction").asText());
                }
            }
            boolean hasBody = !Set.of("GET", "HEAD").contains(method)
                    && (bodyNode != null && !bodyNode.isNull() && !bodyNode.isMissingNode() || step.has("form") || step.has("multipart"));
            if (step.has("multipart")) {
                String boundary = "chainline-" + UUID.randomUUID();
                headers.put("Content-Type", "multipart/form-data; boundary=" + boundary);
                builder.method(method, HttpRequest.BodyPublishers.ofByteArray(multipart(step.get("multipart"), boundary)));
            } else if (step.has("form") || "application/x-www-form-urlencoded".equalsIgnoreCase(step.path("contentType").asText())) {
                headers.put("Content-Type", "application/x-www-form-urlencoded");
                JsonNode form = step.has("form") ? step.get("form") : bodyNode;
                builder.method(method, HttpRequest.BodyPublishers.ofString(formBody(form)));
            } else if (hasBody) {
                String contentType = text(step, "contentType", headers.getOrDefault("Content-Type",
                        "soap".equalsIgnoreCase(step.path("type").asText()) ? "text/xml; charset=utf-8" : "application/json"));
                if (!headers.containsKey("Content-Type") && !headers.containsKey("content-type")) {
                    headers.put("Content-Type", contentType);
                }
                String body = bodyNode == null || bodyNode.isNull()
                        ? ""
                        : bodyNode.isTextual() ? bodyNode.asText() : mapper.writeValueAsString(bodyNode);
                builder.method(method, HttpRequest.BodyPublishers.ofString(body));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            headers.forEach(builder::header);

            HttpClient client = clientFor(connectionConfig);
            boolean download = step.path("download").asBoolean(false) || "bytes".equalsIgnoreCase(step.path("responseType").asText());
            ObjectNode output = mapper.createObjectNode();
            int status;
            if (download) {
                HttpResponse<byte[]> response = sendChecked(client, builder.build(), HttpResponse.BodyHandlers.ofByteArray());
                status = response.statusCode();
                output.put("status", status);
                ObjectNode responseHeaders = output.putObject("headers");
                response.headers().map().forEach((key, values) -> responseHeaders.put(key, String.join(",", values)));
                byte[] bytes = response.body() == null ? new byte[0] : response.body();
                output.put("size", bytes.length);
                output.put("base64", Base64.getEncoder().encodeToString(bytes));
                output.put("contentType", response.headers().firstValue("content-type").orElse(""));
            } else {
                HttpResponse<String> response = sendChecked(client, builder.build(), HttpResponse.BodyHandlers.ofString());
                status = response.statusCode();
                output.put("status", status);
                ObjectNode responseHeaders = output.putObject("headers");
                response.headers().map().forEach((key, values) -> responseHeaders.put(key, String.join(",", values)));
                String contentType = response.headers().firstValue("content-type").orElse("");
                if (contentType.contains("xml") || XmlSupport.looksLikeXml(response.body())
                        || "soap".equalsIgnoreCase(step.path("type").asText())) {
                    output.set("body", XmlSupport.parse(mapper, response.body() == null ? "" : response.body()));
                    output.put("raw", response.body());
                } else {
                    output.set("body", parseBody(response.body()));
                }
            }

            boolean ok = status >= 200 && status < 300;
            if (!ok && !step.path("acceptErrorStatus").asBoolean(false)) {
                return StepResult.fail("HTTP " + status, output);
            }
            if ("graphql".equalsIgnoreCase(step.path("type").asText())
                    && !step.path("acceptGraphqlErrors").asBoolean(false)
                    && hasGraphqlErrors(output.path("body"))) {
                return StepResult.fail("GraphQL errors", output);
            }
            if ("soap".equalsIgnoreCase(step.path("type").asText())
                    && !step.path("acceptSoapFault").asBoolean(false)
                    && XmlSupport.hasFault(output.path("raw").asText(null), output.path("body"))) {
                return StepResult.fail("SOAP Fault", output);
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
            case "oauth2ClientCredentials" -> headers.put("Authorization", "Bearer " + oauthToken(auth, "client_credentials"));
            case "oauth2RefreshToken", "refreshToken", "refresh_token" ->
                    headers.put("Authorization", "Bearer " + oauthToken(auth, "refresh_token"));
            case "jwtBearer", "oauth2JwtBearer", "jwt" ->
                    headers.put("Authorization", "Bearer " + jwtBearerToken(auth));
            case "azuread", "azureAd", "azure" -> headers.put("Authorization", "Bearer " + oauthToken(azureAuth(auth), "client_credentials"));
            case "azuremanagedidentity", "azureManagedIdentity", "managedidentity" ->
                    headers.put("Authorization", "Bearer " + managedIdentityToken(auth));
            default -> throw new IllegalArgumentException("Unsupported REST auth type: " + type);
        }
    }

    private ObjectNode azureAuth(JsonNode auth) {
        ObjectNode copy = mapper.createObjectNode();
        auth.fields().forEachRemaining(entry -> copy.set(entry.getKey(), entry.getValue()));
        if (!copy.hasNonNull("tokenUrl")) {
            String tenant = auth.path("tenantId").asText(auth.path("tenant").asText(""));
            copy.put("tokenUrl", "https://login.microsoftonline.com/" + tenant + "/oauth2/v2.0/token");
        }
        if (!copy.hasNonNull("scope")) {
            copy.put("scope", auth.path("resource").asText("https://graph.microsoft.com/.default"));
        }
        return copy;
    }

    private String managedIdentityToken(JsonNode auth) throws Exception {
        String cacheKey = "msi|" + auth.path("resource").asText(auth.path("scope").asText("")) + "|" + auth.path("clientId").asText("");
        CachedToken cached = tokens.get(cacheKey);
        if (cached != null && cached.expiresAt > System.currentTimeMillis() + 5_000) {
            return cached.token;
        }
        String tokenUrl = auth.path("tokenUrl").asText("");
        HttpRequest request;
        if (!tokenUrl.isBlank()) {
            URI tokenUri = URI.create(tokenUrl);
            OutboundGuard.check(tokenUri);
            request = HttpRequest.newBuilder(tokenUri)
                    .timeout(Duration.ofMillis(properties.getDefaultTimeoutMs()))
                    .GET()
                    .build();
        } else {
            String resource = auth.path("resource").asText(auth.path("scope").asText("https://management.azure.com/"));
            String url = "http://169.254.169.254/metadata/identity/oauth2/token?api-version=2018-02-01&resource=" + enc(resource);
            if (auth.hasNonNull("clientId")) {
                url += "&client_id=" + enc(auth.path("clientId").asText());
            }
            request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(properties.getDefaultTimeoutMs()))
                    .header("Metadata", "true")
                    .GET()
                    .build();
        }
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Managed identity token request failed with HTTP " + response.statusCode());
        }
        JsonNode body = mapper.readTree(response.body());
        String token = body.path("access_token").asText(null);
        if (token == null) {
            throw new IllegalStateException("Managed identity response did not include access_token");
        }
        long expiresIn = body.path("expires_in").asLong(300);
        tokens.put(cacheKey, new CachedToken(token, System.currentTimeMillis() + expiresIn * 1000));
        return token;
    }

    private HttpClient clientFor(JsonNode config) throws Exception {
        JsonNode tls = config.path("tls");
        if (tls.isMissingNode() || tls.isNull() || !tls.hasNonNull("keystore")) {
            return httpClient;
        }
        String key = tls.path("keystore").asText() + "|" + tls.path("truststore").asText("");
        HttpClient cached = clients.get(key);
        if (cached != null) {
            return cached;
        }
        KeyStore keyStore = KeyStore.getInstance(tls.path("keystoreType").asText("PKCS12"));
        try (FileInputStream in = new FileInputStream(tls.path("keystore").asText())) {
            keyStore.load(in, tls.path("keystorePassword").asText("").toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, tls.path("keystorePassword").asText("").toCharArray());
        TrustManagerFactory trusts = null;
        if (tls.hasNonNull("truststore")) {
            KeyStore trustStore = KeyStore.getInstance(tls.path("truststoreType").asText("PKCS12"));
            try (FileInputStream in = new FileInputStream(tls.path("truststore").asText())) {
                trustStore.load(in, tls.path("truststorePassword").asText("").toCharArray());
            }
            trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trusts.init(trustStore);
        }
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(keys.getKeyManagers(), trusts == null ? null : trusts.getTrustManagers(), null);
        HttpClient client = HttpClient.newBuilder().sslContext(ssl).followRedirects(HttpClient.Redirect.NEVER).build();
        clients.put(key, client);
        return client;
    }

    private String formBody(JsonNode form) {
        if (form == null || form.isNull() || form.isMissingNode()) {
            return "";
        }
        if (form.isTextual()) {
            return form.asText();
        }
        Map<String, String> fields = stringMap(form);
        List<String> parts = new ArrayList<>();
        fields.forEach((key, value) -> parts.add(enc(key) + "=" + enc(value)));
        return String.join("&", parts);
    }

    private byte[] multipart(JsonNode multipart, String boundary) {
        StringBuilder body = new StringBuilder();
        JsonNode fields = multipart.path("fields");
        if (fields.isObject()) {
            fields.fields().forEachRemaining(entry -> {
                body.append("--").append(boundary).append("\r\n");
                body.append("Content-Disposition: form-data; name=\"").append(entry.getKey()).append("\"\r\n\r\n");
                body.append(entry.getValue().asText("")).append("\r\n");
            });
        }
        JsonNode files = multipart.path("files");
        if (files.isArray()) {
            for (JsonNode file : files) {
                body.append("--").append(boundary).append("\r\n");
                body.append("Content-Disposition: form-data; name=\"")
                        .append(file.path("name").asText("file"))
                        .append("\"; filename=\"")
                        .append(file.path("filename").asText("upload.bin"))
                        .append("\"\r\n");
                body.append("Content-Type: ").append(file.path("contentType").asText("application/octet-stream")).append("\r\n\r\n");
                body.append(file.path("content").asText("")).append("\r\n");
            }
        }
        body.append("--").append(boundary).append("--\r\n");
        return body.toString().getBytes(StandardCharsets.UTF_8);
    }

    private String oauthToken(JsonNode auth, String grantType) throws Exception {
        String cacheKey = grantType + "|" + auth.path("tokenUrl").asText() + "|" + auth.path("clientId").asText()
                + "|" + auth.path("refreshToken").asText("");
        CachedToken cached = tokens.get(cacheKey);
        if (cached != null && cached.expiresAt > System.currentTimeMillis() + 5_000) {
            return cached.token;
        }
        String form = "grant_type=" + enc(grantType)
                + "&client_id=" + enc(auth.path("clientId").asText(""))
                + "&client_secret=" + enc(auth.path("clientSecret").asText(""));
        if ("refresh_token".equals(grantType)) {
            String refreshToken = auth.path("refreshToken").asText("");
            if (refreshToken.isBlank()) {
                throw new IllegalArgumentException("OAuth refresh token auth requires refreshToken");
            }
            form += "&refresh_token=" + enc(refreshToken);
        }
        if (auth.hasNonNull("scope")) {
            form += "&scope=" + enc(auth.path("scope").asText());
        }
        return requestToken(auth, cacheKey, form);
    }

    private String jwtBearerToken(JsonNode auth) throws Exception {
        String cacheKey = "jwt|" + auth.path("tokenUrl").asText() + "|" + auth.path("issuer").asText(auth.path("clientId").asText(""))
                + "|" + auth.path("subject").asText("");
        CachedToken cached = tokens.get(cacheKey);
        if (cached != null && cached.expiresAt > System.currentTimeMillis() + 5_000) {
            return cached.token;
        }
        String issuer = auth.path("issuer").asText(auth.path("clientId").asText("chainline"));
        String subject = auth.path("subject").asText(issuer);
        String audience = auth.path("audience").asText(auth.path("tokenUrl").asText(""));
        String assertion = JwtSigner.sign(
                mapper,
                auth.path("algorithm").asText("HS256"),
                issuer,
                subject,
                audience,
                auth.path("expiresIn").asLong(300),
                auth.path("signingKey").asText(auth.path("clientSecret").asText("")),
                auth.path("privateKey").asText(""));
        String form = "grant_type=" + enc("urn:ietf:params:oauth:grant-type:jwt-bearer")
                + "&assertion=" + enc(assertion);
        if (auth.hasNonNull("clientId")) {
            form += "&client_id=" + enc(auth.path("clientId").asText());
        }
        if (auth.hasNonNull("scope")) {
            form += "&scope=" + enc(auth.path("scope").asText());
        }
        return requestToken(auth, cacheKey, form);
    }

    private String requestToken(JsonNode auth, String cacheKey, String form) throws Exception {
        URI tokenUri = URI.create(required(auth, "tokenUrl"));
        OutboundGuard.check(tokenUri);
        HttpRequest request = HttpRequest.newBuilder(tokenUri)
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

    private <T> HttpResponse<T> sendChecked(
            HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler) throws Exception {
        HttpRequest current = request;
        for (int hop = 0; hop < 6; hop++) {
            OutboundGuard.check(current.uri());
            HttpResponse<T> response = client.send(current, handler);
            int status = response.statusCode();
            if (status < 300 || status >= 400 || status == 304) {
                return response;
            }
            String location = response.headers().firstValue("location").orElse(null);
            if (location == null || location.isBlank()) {
                return response;
            }
            URI next = current.uri().resolve(location);
            OutboundGuard.check(next);
            boolean sameHost = current.uri().getHost() != null
                    && current.uri().getHost().equalsIgnoreCase(next.getHost());
            HttpRequest.Builder nextBuilder = HttpRequest.newBuilder(next)
                    .timeout(current.timeout().orElse(Duration.ofMillis(properties.getDefaultTimeoutMs())));
            current.headers().map().forEach((key, values) -> {
                if ("host".equalsIgnoreCase(key)) {
                    return;
                }
                if (!sameHost && ("authorization".equalsIgnoreCase(key) || "cookie".equalsIgnoreCase(key))) {
                    return;
                }
                values.forEach(value -> nextBuilder.header(key, value));
            });
            if (status == 307 || status == 308) {
                nextBuilder.method(current.method(), current.bodyPublisher().orElse(HttpRequest.BodyPublishers.noBody()));
            } else {
                nextBuilder.GET();
            }
            current = nextBuilder.build();
        }
        throw new IllegalStateException("Too many redirects");
    }

    private URI buildUri(String baseUrl, String path, Map<String, String> query) {
        if (path.startsWith("http://") || path.startsWith("https://")) {
            return URI.create(path);
        }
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

    private boolean hasGraphqlErrors(JsonNode body) {
        JsonNode errors = body.path("errors");
        return errors.isArray() && !errors.isEmpty();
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
