package com.chainline.connector;

import java.util.Locale;
import java.util.regex.Pattern;

public final class SqlIdentifiers {
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private SqlIdentifiers() {}

    public static String require(String value, String label) {
        if (value == null || !IDENT.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + label + ": " + value);
        }
        return value;
    }

    public static String quote(String dialect, String identifier) {
        String safe = require(identifier, "identifier");
        return switch (dialect) {
            case "mysql", "h2" -> "`" + safe + "`";
            case "sqlserver" -> "[" + safe + "]";
            case "snowflake" -> "\"" + safe.toUpperCase(Locale.ROOT) + "\"";
            case "oracle" -> "\"" + safe.toUpperCase(Locale.ROOT) + "\"";
            default -> throw new IllegalArgumentException("Unsupported database dialect: " + dialect);
        };
    }

    public static String qualify(String dialect, String schema, String name) {
        String quotedName = quote(dialect, name);
        if (schema == null || schema.isBlank()) {
            return quotedName;
        }
        return quote(dialect, schema) + "." + quotedName;
    }
}
