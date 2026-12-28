package com.chainline.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class SecretRedactor {
    private static final Set<String> SECRET_KEYS = Set.of(
            "password",
            "token",
            "clientsecret",
            "secret",
            "secretkey",
            "privatekey",
            "apikey",
            "authorization",
            "cookie",
            "setcookie",
            "accesstoken",
            "refreshtoken",
            "idtoken",
            "credentials",
            "userpassword",
            "unicodepwd",
            "keystorepassword",
            "truststorepassword",
            "passphrase",
            "signingkey");
    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization",
            "proxyauthorization",
            "cookie",
            "setcookie",
            "xapikey",
            "xauthtoken",
            "xaccesstoken",
            "xchainlinekey");

    public JsonNode redact(JsonNode node) {
        return redact(node, true);
    }

    public JsonNode redactPayload(JsonNode node) {
        return redact(node, false);
    }

    public String redactText(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        return scrubPatterns(text);
    }

    private JsonNode redact(JsonNode node, boolean connectionConfig) {
        if (node == null || node.isNull()) {
            return node;
        }
        Set<String> secrets = new LinkedHashSet<>();
        collectSecrets(node, connectionConfig, false, secrets);
        JsonNode copy = node.deepCopy();
        redactInPlace(copy, connectionConfig, false);
        scrubSecrets(copy, secrets);
        return copy;
    }

    private void collectSecrets(JsonNode node, boolean connectionConfig, boolean headerMap, Set<String> secrets) {
        if (node instanceof ObjectNode object) {
            object.fields().forEachRemaining(entry -> {
                JsonNode child = entry.getValue();
                if (shouldRedact(entry.getKey(), connectionConfig, headerMap) && child != null && child.isValueNode()) {
                    remember(secrets, child.asText(""));
                } else if (isHeaderMap(entry.getKey())) {
                    collectSecrets(child, connectionConfig, true, secrets);
                } else {
                    collectSecrets(child, connectionConfig, false, secrets);
                }
            });
        } else if (node != null && node.isArray()) {
            node.forEach(child -> collectSecrets(child, connectionConfig, headerMap, secrets));
        }
    }

    private void remember(Set<String> secrets, String value) {
        if (value != null && value.length() >= 4) {
            secrets.add(value);
            if (value.regionMatches(true, 0, "Bearer ", 0, 7) && value.length() > 11) {
                secrets.add(value.substring(7).trim());
            }
        }
    }

    private void redactInPlace(JsonNode node, boolean connectionConfig, boolean headerMap) {
        if (node instanceof ObjectNode object) {
            List<String> fields = new ArrayList<>();
            object.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) {
                JsonNode child = object.get(field);
                if (shouldRedact(field, connectionConfig, headerMap) && child != null && child.isValueNode() && !child.asText("").isBlank()) {
                    object.put(field, "");
                    object.put(field + "Set", true);
                } else if (isHeaderMap(field)) {
                    redactInPlace(child, connectionConfig, true);
                } else {
                    redactInPlace(child, connectionConfig, false);
                }
            }
        } else if (node.isArray()) {
            node.forEach(child -> redactInPlace(child, connectionConfig, headerMap));
        }
    }

    private void scrubSecrets(JsonNode node, Set<String> secrets) {
        if (node instanceof ObjectNode object) {
            List<String> fields = new ArrayList<>();
            object.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) {
                JsonNode child = object.get(field);
                if (child != null && child.isTextual()) {
                    object.put(field, scrub(child.asText(), secrets));
                } else {
                    scrubSecrets(child, secrets);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode child = array.get(i);
                if (child != null && child.isTextual()) {
                    array.set(i, TextNode.valueOf(scrub(child.asText(), secrets)));
                } else {
                    scrubSecrets(child, secrets);
                }
            }
        }
    }

    private String scrub(String text, Set<String> secrets) {
        String scrubbed = scrubPatterns(text);
        for (String secret : secrets) {
            if (!secret.isBlank() && scrubbed.contains(secret)) {
                scrubbed = scrubbed.replace(secret, "");
            }
        }
        return scrubbed;
    }

    private String scrubPatterns(String text) {
        return text.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._\\-]+", "$1")
                .replaceAll("(?i)((?:password|secret|token)\\s*[=:]\\s*)\\S+", "$1");
    }

    private boolean shouldRedact(String field, boolean connectionConfig, boolean headerMap) {
        String key = normalize(field);
        if (headerMap && SENSITIVE_HEADERS.contains(key)) {
            return true;
        }
        if (SECRET_KEYS.contains(key) || key.endsWith("password") || key.endsWith("secret") || key.endsWith("token")) {
            return true;
        }
        return connectionConfig && "value".equals(key);
    }

    private boolean isHeaderMap(String field) {
        String key = normalize(field);
        return "headers".equals(key) || "defaultheaders".equals(key);
    }

    private String normalize(String field) {
        return field.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    }
}
