package com.chainline.connector;

public final class SftpPaths {
    private SftpPaths() {}

    public static String confine(String root, String path) {
        String requested = path == null || path.isBlank() ? "." : path.trim();
        if (requested.indexOf('\0') >= 0 || requested.contains("\\")) {
            throw new IllegalArgumentException("SFTP path is not allowed");
        }
        String normalized = normalize(requested);
        if (root == null || root.isBlank()) {
            if (normalized.equals("..") || normalized.startsWith("../") || normalized.contains("/../") || normalized.endsWith("/..")) {
                throw new IllegalArgumentException("SFTP path is outside the connection root");
            }
            return requested.startsWith("/") ? normalized : requested;
        }
        String base = normalize(root.trim());
        String resolved = requested.startsWith("/") ? normalized : normalize(base + "/" + requested);
        if (!resolved.equals(base) && !resolved.startsWith(base.endsWith("/") ? base : base + "/")) {
            throw new IllegalArgumentException("SFTP path is outside the connection root");
        }
        return resolved;
    }

    private static String normalize(String path) {
        boolean absolute = path.startsWith("/");
        String[] parts = path.split("/");
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (stack.isEmpty()) {
                    throw new IllegalArgumentException("SFTP path is outside the connection root");
                }
                stack.removeLast();
                continue;
            }
            stack.addLast(part);
        }
        String joined = String.join("/", stack);
        if (absolute) {
            return "/" + joined;
        }
        return joined.isEmpty() ? "." : joined;
    }
}
