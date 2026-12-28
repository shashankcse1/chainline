package com.chainline.connector;

import com.chainline.config.ChainlineProperties;
import com.chainline.store.ScriptEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public class ScriptConnector {
    private final ObjectMapper mapper;
    private final ChainlineProperties properties;

    public ScriptConnector(ObjectMapper mapper, ChainlineProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    public StepResult execute(ScriptEntity script, JsonNode envelope, Integer stepTimeoutMs) {
        Path dir = null;
        try {
            String runtime = script.getRuntime() == null ? "bash" : script.getRuntime().toLowerCase(Locale.ROOT);
            dir = Files.createTempDirectory("chainline-script-");
            restrict(dir, "rwx------");
            Path scriptFile = dir.resolve(runtime.equals("powershell") ? "step.ps1" : "step.sh");
            Files.writeString(scriptFile, script.getSource(), StandardCharsets.UTF_8);
            restrict(scriptFile, "rwx------");

            List<String> command = switch (runtime) {
                case "bash", "shell", "sh" -> List.of("bash", scriptFile.toAbsolutePath().toString());
                case "powershell", "pwsh" -> List.of(powershellBinary(), "-NoProfile", "-File", scriptFile.toAbsolutePath().toString());
                default -> throw new IllegalArgumentException("Unsupported script runtime: " + runtime);
            };

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(dir.toFile());
            builder.redirectErrorStream(false);
            Process process = builder.start();
            process.getOutputStream().write(mapper.writeValueAsBytes(envelope));
            process.getOutputStream().close();

            int timeout = stepTimeoutMs != null
                    ? stepTimeoutMs
                    : script.getTimeoutMs() != null ? script.getTimeoutMs() : properties.getDefaultTimeoutMs();
            boolean finished = process.waitFor(timeout, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return StepResult.fail("Script timed out after " + timeout + " ms", null);
            }

            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            if (stdout.length() + stderr.length() > properties.getMaxPayloadBytes()) {
                return StepResult.fail("Script output exceeded size limit", null);
            }

            ObjectNode output = mapper.createObjectNode();
            output.put("exitCode", process.exitValue());
            output.put("stdout", stdout);
            output.put("stderr", stderr);
            output.set("output", parseStdout(stdout));

            if (process.exitValue() != 0) {
                return StepResult.fail("Script exited with code " + process.exitValue(), output);
            }
            return StepResult.ok(output);
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), null);
        } finally {
            if (dir != null) {
                deleteQuietly(dir);
            }
        }
    }

    private String powershellBinary() {
        if (Files.isExecutable(Path.of("/usr/bin/pwsh")) || commandExists("pwsh")) {
            return "pwsh";
        }
        if (commandExists("powershell")) {
            return "powershell";
        }
        throw new IllegalStateException("PowerShell runtime is not installed. Install pwsh or use bash.");
    }

    private boolean commandExists(String command) {
        try {
            Process process = new ProcessBuilder("bash", "-lc", "command -v " + command).start();
            return process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    private JsonNode parseStdout(String stdout) {
        String trimmed = stdout == null ? "" : stdout.trim();
        if (trimmed.isEmpty()) {
            return mapper.nullNode();
        }
        try {
            return mapper.readTree(trimmed);
        } catch (Exception ignored) {
            return mapper.getNodeFactory().textNode(trimmed);
        }
    }

    private void restrict(Path path, String permissions) {
        try {
            Files.setPosixFilePermissions(path, posix(permissions));
        } catch (Exception ignored) {
            // The filesystem does not support POSIX permissions.
        }
    }

    private Set<PosixFilePermission> posix(String permissions) {
        return java.nio.file.attribute.PosixFilePermissions.fromString(permissions);
    }

    private void deleteQuietly(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
