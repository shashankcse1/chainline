package com.chainline.connector;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

public final class LdapFilters {
    private LdapFilters() {}

    public static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '\\' -> escaped.append("\\5c");
                case '*' -> escaped.append("\\2a");
                case '(' -> escaped.append("\\28");
                case ')' -> escaped.append("\\29");
                case '\0' -> escaped.append("\\00");
                default -> escaped.append(ch);
            }
        }
        return escaped.toString();
    }

    public static String fromConfig(JsonNode filter) {
        if (filter == null || filter.isNull() || filter.isMissingNode()) {
            return "(objectClass=*)";
        }
        if (filter.isTextual()) {
            String raw = filter.asText().trim();
            if (raw.isEmpty()) {
                return "(objectClass=*)";
            }
            if (!raw.startsWith("(") || !raw.endsWith(")")) {
                throw new IllegalArgumentException("LDAP filter must be enclosed in parentheses");
            }
            return raw;
        }
        if (!filter.isObject()) {
            throw new IllegalArgumentException("filter must be a string or object");
        }
        return compile(filter);
    }

    private static String compile(JsonNode node) {
        if (node.has("and")) {
            return join("&", node.get("and"));
        }
        if (node.has("or")) {
            return join("|", node.get("or"));
        }
        if (node.has("not")) {
            return "(!" + compile(node.get("not")) + ")";
        }
        String attribute = requireAttribute(node.path("attribute").asText(null));
        if (node.has("equals")) {
            return "(" + attribute + "=" + escape(text(node.get("equals"))) + ")";
        }
        if (node.path("present").asBoolean(false)) {
            return "(" + attribute + "=*)";
        }
        if (node.has("contains")) {
            return "(" + attribute + "=*" + escape(text(node.get("contains"))) + "*)";
        }
        if (node.has("startsWith")) {
            return "(" + attribute + "=" + escape(text(node.get("startsWith"))) + "*)";
        }
        if (node.has("endsWith")) {
            return "(" + attribute + "=*" + escape(text(node.get("endsWith"))) + ")";
        }
        throw new IllegalArgumentException("Unsupported LDAP filter object");
    }

    private static String join(String operator, JsonNode items) {
        if (items == null || !items.isArray() || items.isEmpty()) {
            throw new IllegalArgumentException("LDAP " + operator + " filter requires a non-empty array");
        }
        List<String> parts = new ArrayList<>();
        items.forEach(item -> parts.add(compile(item)));
        return "(" + operator + String.join("", parts) + ")";
    }

    private static String requireAttribute(String attribute) {
        if (attribute == null || !attribute.matches("[A-Za-z][A-Za-z0-9-]*")) {
            throw new IllegalArgumentException("Invalid LDAP attribute: " + attribute);
        }
        return attribute;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? "" : node.asText();
    }
}
