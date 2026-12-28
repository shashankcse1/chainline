package com.chainline.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class TemplateResolver {
    private static final Pattern TOKEN = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*}}");
    private final ObjectMapper mapper;

    public TemplateResolver(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public JsonNode resolve(JsonNode template, JsonNode context) {
        if (template == null || template.isNull() || template.isMissingNode()) {
            return NullNode.getInstance();
        }
        if (template.isTextual()) {
            return resolveText(template.asText(), context);
        }
        if (template.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            template.forEach(item -> out.add(resolve(item, context)));
            return out;
        }
        if (template.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            template.fields().forEachRemaining(entry -> out.set(entry.getKey(), resolve(entry.getValue(), context)));
            return out;
        }
        return template;
    }

    public JsonNode lookup(String path, JsonNode context) {
        JsonNode current = context;
        for (String part : path.split("\\.")) {
            if (current == null || current.isNull() || current.isMissingNode()) {
                return NullNode.getInstance();
            }
            if (current.isArray() && part.matches("\\d+")) {
                current = current.get(Integer.parseInt(part));
            } else {
                current = current.get(part);
            }
        }
        return current == null ? NullNode.getInstance() : current;
    }

    private JsonNode resolveText(String text, JsonNode context) {
        Matcher matcher = TOKEN.matcher(text);
        if (!matcher.find()) {
            return TextNode.valueOf(text);
        }
        if (matcher.start() == 0 && matcher.end() == text.length()) {
            return lookup(matcher.group(1).trim(), context);
        }
        matcher.reset();
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            JsonNode value = lookup(matcher.group(1).trim(), context);
            String replacement = value == null || value.isNull() || value.isMissingNode()
                    ? ""
                    : value.isValueNode() ? value.asText() : value.toString();
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(buffer);
        return TextNode.valueOf(buffer.toString());
    }
}
