package com.chainline.connector;

import java.util.Locale;
import java.util.regex.Pattern;

public final class JdbcUrls {
    private static final Pattern SAFE_HOST = Pattern.compile("[A-Za-z0-9._:\\[\\]-]+");
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    private JdbcUrls() {}

    public static String requireUrl(String dialect, String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("jdbcUrl is required");
        }
        String trimmed = url.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.contains("init=")
                || lower.contains("runscript")
                || lower.contains("javascript")
                || lower.contains("trace_level_file")
                || lower.contains("allowloadlocalinfile=true")
                || lower.contains("allowlocalinfile=true")) {
            throw new IllegalArgumentException("JDBC URL contains a disallowed option");
        }
        String prefix = switch (dialect) {
            case "mysql" -> "jdbc:mysql:";
            case "sqlserver" -> "jdbc:sqlserver:";
            case "snowflake" -> "jdbc:snowflake:";
            case "h2" -> "jdbc:h2:";
            case "oracle" -> "jdbc:oracle:";
            default -> throw new IllegalArgumentException("Unsupported database kind: " + dialect);
        };
        if (!lower.startsWith(prefix)) {
            throw new IllegalArgumentException("jdbcUrl does not match the connection kind");
        }
        return trimmed;
    }

    public static String requireHost(String host) {
        if (host == null || !SAFE_HOST.matcher(host).matches()) {
            throw new IllegalArgumentException("Invalid database host");
        }
        return host;
    }

    public static String requireName(String value, String label) {
        if (value == null || !SAFE_NAME.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + label);
        }
        return value;
    }
}
