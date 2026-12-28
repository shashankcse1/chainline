package com.chainline.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Properties;
import java.util.Vector;
import org.springframework.stereotype.Component;

@Component
public class SftpConnector {
    private final ObjectMapper mapper;

    public SftpConnector(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public StepResult execute(JsonNode config, JsonNode step) {
        Session session = null;
        ChannelSftp channel = null;
        try {
            session = open(config);
            channel = (ChannelSftp) session.openChannel("sftp");
            channel.connect(config.path("timeoutMs").asInt(15000));
            String operation = step.path("operation").asText("read").toLowerCase(Locale.ROOT);
            String path = SftpPaths.confine(config.path("root").asText(null), step.path("path").asText(""));
            return switch (operation) {
                case "read" -> read(channel, path);
                case "write" -> write(channel, path, step);
                case "list" -> list(channel, path);
                case "delete" -> delete(channel, path);
                default -> StepResult.fail("Unsupported SFTP operation: " + operation, null);
            };
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), null);
        } finally {
            if (channel != null) {
                channel.disconnect();
            }
            if (session != null) {
                session.disconnect();
            }
        }
    }

    public StepResult test(JsonNode config) {
        Session session = null;
        try {
            session = open(config);
            ObjectNode output = mapper.createObjectNode();
            output.put("ok", session.isConnected());
            return StepResult.ok(output);
        } catch (Exception ex) {
            return StepResult.fail(ex.getMessage(), null);
        } finally {
            if (session != null) {
                session.disconnect();
            }
        }
    }

    private Session open(JsonNode config) throws Exception {
        JSch jsch = new JSch();
        boolean strict = !config.has("strictHostKeyChecking") || config.path("strictHostKeyChecking").asBoolean(true);
        if (config.hasNonNull("knownHosts")) {
            jsch.setKnownHosts(config.path("knownHosts").asText());
        } else if (strict) {
            throw new IllegalArgumentException("SFTP strict host checking requires knownHosts");
        }
        if (config.hasNonNull("privateKey")) {
            jsch.addIdentity("chainline", config.path("privateKey").asText().getBytes(StandardCharsets.UTF_8), null,
                    config.path("passphrase").asText("").getBytes(StandardCharsets.UTF_8));
        }
        Session session = jsch.getSession(
                config.path("username").asText(""),
                required(config, "host"),
                config.path("port").asInt(22));
        if (config.hasNonNull("password")) {
            session.setPassword(config.path("password").asText());
        }
        Properties props = new Properties();
        props.put("StrictHostKeyChecking", strict ? "yes" : "no");
        session.setConfig(props);
        session.connect(config.path("timeoutMs").asInt(15000));
        return session;
    }

    private StepResult read(ChannelSftp channel, String path) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        channel.get(path, out);
        byte[] bytes = out.toByteArray();
        ObjectNode output = mapper.createObjectNode();
        output.put("path", path);
        output.put("size", bytes.length);
        output.put("content", new String(bytes, StandardCharsets.UTF_8));
        output.put("base64", Base64.getEncoder().encodeToString(bytes));
        return StepResult.ok(output);
    }

    private StepResult write(ChannelSftp channel, String path, JsonNode step) throws Exception {
        byte[] bytes;
        if (step.has("base64")) {
            bytes = Base64.getDecoder().decode(step.path("base64").asText(""));
        } else if (step.has("content") && !step.get("content").isTextual()) {
            bytes = mapper.writeValueAsBytes(step.get("content"));
        } else {
            bytes = step.path("content").asText("").getBytes(StandardCharsets.UTF_8);
        }
        channel.put(new ByteArrayInputStream(bytes), path);
        ObjectNode output = mapper.createObjectNode();
        output.put("path", path);
        output.put("size", bytes.length);
        output.put("written", true);
        return StepResult.ok(output);
    }

    private StepResult list(ChannelSftp channel, String path) throws Exception {
        @SuppressWarnings("unchecked")
        Vector<ChannelSftp.LsEntry> entries = channel.ls(path == null || path.isBlank() ? "." : path);
        ObjectNode output = mapper.createObjectNode();
        ArrayNode names = output.putArray("entries");
        for (ChannelSftp.LsEntry entry : entries) {
            names.add(entry.getFilename());
        }
        output.put("count", names.size());
        return StepResult.ok(output);
    }

    private StepResult delete(ChannelSftp channel, String path) throws Exception {
        channel.rm(path);
        ObjectNode output = mapper.createObjectNode();
        output.put("deleted", true);
        output.put("path", path);
        return StepResult.ok(output);
    }

    private String required(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + field);
        }
        return value;
    }
}
