package com.chainline.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class SecretRedactor {
    private static final Set<String> SECRET_KEYS = Set.of(
            "password", "token", "clientsecret", "secret", "privatekey", "apikey", "value");

    public JsonNode redact(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        JsonNode copy = node.deepCopy();
        redactInPlace(copy);
        return copy;
    }

    private void redactInPlace(JsonNode node) {
        if (node instanceof ObjectNode object) {
            Iterator<String> names = object.fieldNames();
            java.util.List<String> fields = new java.util.ArrayList<>();
            names.forEachRemaining(fields::add);
            for (String field : fields) {
                JsonNode child = object.get(field);
                if (isSecret(field) && child != null && child.isValueNode() && !child.asText("").isBlank()) {
                    object.put(field, "");
                    object.put(field + "Set", true);
                } else {
                    redactInPlace(child);
                }
            }
        } else if (node.isArray()) {
            node.forEach(this::redactInPlace);
        }
    }

    private boolean isSecret(String field) {
        String key = field.toLowerCase(Locale.ROOT).replace("_", "");
        return SECRET_KEYS.contains(key) || key.endsWith("password") || key.endsWith("secret") || key.endsWith("token");
    }
}
