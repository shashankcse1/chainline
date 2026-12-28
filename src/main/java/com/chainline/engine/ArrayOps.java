package com.chainline.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ArrayOps {
    private ArrayOps() {}

    public static ArrayNode requireArray(JsonNode value, String label) {
        if (value == null || !value.isArray()) {
            throw new IllegalArgumentException(label + " must resolve to an array");
        }
        return (ArrayNode) value;
    }

    public static ArrayNode filter(ObjectMapper mapper, ArrayNode items, JsonNode where, TemplateResolver templates) {
        ArrayNode kept = mapper.createArrayNode();
        for (JsonNode item : items) {
            ObjectNode context = mapper.createObjectNode();
            context.set("item", item);
            if (matches(where, item, context, templates)) {
                kept.add(item);
            }
        }
        return kept;
    }

    public static ArrayNode flatten(ObjectMapper mapper, ArrayNode items) {
        ArrayNode flat = mapper.createArrayNode();
        flattenInto(items, flat);
        return flat;
    }

    public static ObjectNode groupBy(ObjectMapper mapper, ArrayNode items, String path, TemplateResolver templates) {
        Map<String, ArrayNode> groups = new LinkedHashMap<>();
        for (JsonNode item : items) {
            JsonNode keyNode = path == null || path.isBlank() ? item : templates.lookup(path, item);
            String key = keyNode == null || keyNode.isNull() || keyNode.isMissingNode() ? "" : keyNode.asText();
            groups.computeIfAbsent(key, ignored -> mapper.createArrayNode()).add(item);
        }
        ObjectNode output = mapper.createObjectNode();
        groups.forEach(output::set);
        return output;
    }

    public static ObjectNode aggregate(ObjectMapper mapper, ArrayNode items, String op, String path, TemplateResolver templates) {
        String operation = op == null || op.isBlank() ? "count" : op.toLowerCase();
        ObjectNode output = mapper.createObjectNode();
        output.put("op", operation);
        output.put("count", items.size());
        if ("count".equals(operation)) {
            output.put("value", items.size());
            return output;
        }
        double sum = 0;
        Double min = null;
        Double max = null;
        int seen = 0;
        for (JsonNode item : items) {
            JsonNode value = path == null || path.isBlank() ? item : templates.lookup(path, item);
            if (value == null || !value.isNumber()) {
                continue;
            }
            double number = value.asDouble();
            sum += number;
            min = min == null ? number : Math.min(min, number);
            max = max == null ? number : Math.max(max, number);
            seen++;
        }
        output.put("seen", seen);
        switch (operation) {
            case "sum" -> output.put("value", sum);
            case "min" -> output.put("value", min == null ? 0 : min);
            case "max" -> output.put("value", max == null ? 0 : max);
            case "avg", "average" -> output.put("value", seen == 0 ? 0 : sum / seen);
            default -> throw new IllegalArgumentException("Unsupported aggregate op: " + operation);
        }
        return output;
    }

    public static ObjectNode chunk(ObjectMapper mapper, ArrayNode items, int size) {
        int chunkSize = Math.max(1, size);
        ArrayNode chunks = mapper.createArrayNode();
        ArrayNode current = mapper.createArrayNode();
        for (JsonNode item : items) {
            current.add(item);
            if (current.size() == chunkSize) {
                chunks.add(current);
                current = mapper.createArrayNode();
            }
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }
        ObjectNode output = mapper.createObjectNode();
        output.put("size", chunkSize);
        output.put("count", chunks.size());
        output.set("chunks", chunks);
        return output;
    }

    private static void flattenInto(JsonNode node, ArrayNode flat) {
        if (node != null && node.isArray()) {
            node.forEach(child -> flattenInto(child, flat));
            return;
        }
        flat.add(node);
    }

    private static boolean matches(JsonNode where, JsonNode item, ObjectNode context, TemplateResolver templates) {
        if (where == null || where.isMissingNode() || where.isNull()) {
            return true;
        }
        JsonNode resolved = templates.resolve(where, context);
        if (resolved.has("path")) {
            JsonNode value = templates.lookup(resolved.path("path").asText().replace("{{", "").replace("}}", "").trim(), item.isObject() ? item : context);
            if (resolved.path("path").asText().startsWith("item.")) {
                value = templates.lookup(resolved.path("path").asText(), context);
            }
            if (resolved.has("equals")) {
                return value.asText("").equals(resolved.path("equals").asText());
            }
            if (resolved.has("notEquals")) {
                return !value.asText("").equals(resolved.path("notEquals").asText());
            }
            if (resolved.path("truthy").asBoolean(false)) {
                return !value.isNull() && !value.asText("").isBlank() && !"false".equalsIgnoreCase(value.asText());
            }
            if (resolved.path("exists").asBoolean(false)) {
                return value != null && !value.isNull() && !value.isMissingNode();
            }
        }
        return resolved.asBoolean(false) || (!resolved.isNull() && !resolved.asText("").isBlank());
    }
}
