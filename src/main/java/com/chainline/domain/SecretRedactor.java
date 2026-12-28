package com.chainline.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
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
            "xaccesstoken");

    public JsonNode redact(JsonNode node) {
        return redact(node, true);
    }

    public JsonNode redactPayload(JsonNode node) {
        return redact(node, false);
    }

    private JsonNode redact(JsonNode node, boolean connectionConfig) {
        if (node == null || node.isNull()) {
            return node;
        }
        JsonNode copy = node.deepCopy();
        redactInPlace(copy, connectionConfig, false);
        return copy;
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
