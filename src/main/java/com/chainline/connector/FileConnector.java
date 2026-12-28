package com.chainline.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

@Component
public class FileConnector {
    private final ObjectMapper mapper;

    public FileConnector(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public StepResult execute(JsonNode config, JsonNode step) {
        try {
            Path root = root(config);
            String operation = step.path("operation").asText("read").toLowerCase(Locale.ROOT);
            Path target = resolve(root, step.path("path").asText(""));
            return switch (operation) {
                case "read" -> read(target);
                case "write" -> write(target, step);
                case "list" -> list(target);
                case "delete" -> delete(target);
                default -> StepResult.fail("Unsupported file operation: " + operation, null);
            };
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), null);
        }
    }

    public StepResult test(JsonNode config) {
        try {
            Path root = root(config);
            Files.createDirectories(root);
            ObjectNode output = mapper.createObjectNode();
            output.put("ok", Files.isDirectory(root));
            output.put("root", root.toString());
            return StepResult.ok(output);
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage(), null);
        }
    }

    private StepResult read(Path target) throws Exception {
        if (!Files.exists(target)) {
            return StepResult.fail("File not found: " + target.getFileName(), null);
        }
        byte[] bytes = Files.readAllBytes(target);
        ObjectNode output = mapper.createObjectNode();
        output.put("path", target.getFileName().toString());
        output.put("size", bytes.length);
        String text = new String(bytes, StandardCharsets.UTF_8);
        output.put("content", text);
        output.put("base64", Base64.getEncoder().encodeToString(bytes));
        try {
            output.set("json", mapper.readTree(text));
        } catch (Exception ignored) {
            // Keep text content when the file is not JSON.
        }
        return StepResult.ok(output);
    }

    private StepResult write(Path target, JsonNode step) throws Exception {
        Files.createDirectories(target.getParent());
        byte[] bytes;
        if (step.has("base64")) {
            bytes = Base64.getDecoder().decode(step.path("base64").asText(""));
        } else if (step.has("content") && !step.get("content").isTextual()) {
            bytes = mapper.writeValueAsBytes(step.get("content"));
        } else {
            bytes = step.path("content").asText("").getBytes(StandardCharsets.UTF_8);
        }
        Files.write(target, bytes);
        ObjectNode output = mapper.createObjectNode();
        output.put("path", target.getFileName().toString());
        output.put("size", bytes.length);
        output.put("written", true);
        return StepResult.ok(output);
    }

    private StepResult list(Path target) throws Exception {
        ObjectNode output = mapper.createObjectNode();
        ArrayNode entries = output.putArray("entries");
        if (Files.isDirectory(target)) {
            try (Stream<Path> stream = Files.list(target)) {
                stream.forEach(path -> entries.add(path.getFileName().toString()));
            }
        }
        output.put("count", entries.size());
        return StepResult.ok(output);
    }

    private StepResult delete(Path target) throws Exception {
        boolean deleted = Files.deleteIfExists(target);
        ObjectNode output = mapper.createObjectNode();
        output.put("deleted", deleted);
        return StepResult.ok(output);
    }

    private Path root(JsonNode config) {
        String root = config.path("root").asText("./data/files");
        return Path.of(root).toAbsolutePath().normalize();
    }

    static Path resolve(Path root, String relative) {
        if (relative != null && relative.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Path is outside the connection root");
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path target = normalizedRoot.resolve(relative == null ? "" : relative).normalize();
        if (!target.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("Path is outside the connection root");
        }
        try {
            Path realRoot = Files.exists(normalizedRoot) ? normalizedRoot.toRealPath() : normalizedRoot;
            Path probe = target;
            while (probe != null && !Files.exists(probe)) {
                probe = probe.getParent();
            }
            if (probe != null && Files.exists(probe) && !inside(realRoot, probe.toRealPath())) {
                throw new IllegalArgumentException("Path is outside the connection root");
            }
            if (Files.exists(target)) {
                Path realTarget = target.toRealPath();
                if (!inside(realRoot, realTarget)) {
                    throw new IllegalArgumentException("Path is outside the connection root");
                }
                return realTarget;
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Path could not be resolved");
        }
        return target;
    }

    private static boolean inside(Path root, Path candidate) {
        return candidate.equals(root) || candidate.startsWith(root);
    }
}
