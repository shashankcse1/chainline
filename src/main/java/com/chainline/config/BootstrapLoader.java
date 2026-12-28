package com.chainline.config;

import com.chainline.engine.CatalogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class BootstrapLoader implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(BootstrapLoader.class);
    private final ChainlineProperties properties;
    private final CatalogService catalog;
    private final ObjectMapper jsonMapper;
    private final ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());

    public BootstrapLoader(ChainlineProperties properties, CatalogService catalog, ObjectMapper jsonMapper) {
        this.properties = properties;
        this.catalog = catalog;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        Path dir = Path.of(properties.getConfigDir());
        if (!Files.isDirectory(dir)) {
            log.info("No config directory at {}", dir.toAbsolutePath());
            return;
        }
        loadArray(dir, "connections", (node, create) -> catalog.saveConnection(node, create));
        loadArray(dir, "scripts", (node, create) -> catalog.saveScript(node, create));
        loadArray(dir, "workflows", (node, create) -> catalog.saveWorkflow(node, create));
    }

    private boolean catalogConnectionMissing(JsonNode node) {
        try {
            catalog.getConnection(node.path("id").asText());
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    private boolean catalogScriptMissing(JsonNode node) {
        try {
            catalog.requireScript(node.path("id").asText());
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    private boolean catalogWorkflowMissing(JsonNode node) {
        try {
            catalog.getWorkflow(node.path("id").asText());
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    private void loadArray(Path dir, String name, Loader loader) throws IOException {
        Path json = dir.resolve(name + ".json");
        Path yaml = dir.resolve(name + ".yml");
        Path yamlAlt = dir.resolve(name + ".yaml");
        Path file = Files.exists(json) ? json : Files.exists(yaml) ? yaml : Files.exists(yamlAlt) ? yamlAlt : null;
        if (file == null) {
            return;
        }
        ObjectMapper mapper = file.getFileName().toString().endsWith(".json") ? jsonMapper : yamlMapper;
        JsonNode root = mapper.readTree(file.toFile());
        JsonNode items = root.isArray() ? root : root.path(name);
        if (!items.isArray()) {
            throw new IllegalArgumentException(file + " must contain an array");
        }
        try (Stream<JsonNode> stream = stream(items)) {
            stream.forEach(item -> {
                boolean create = switch (name) {
                    case "connections" -> catalogConnectionMissing(item);
                    case "scripts" -> catalogScriptMissing(item);
                    default -> catalogWorkflowMissing(item);
                };
                if (create) {
                    loader.load(item, true);
                }
            });
        }
        log.info("Loaded {} from {}", name, file);
    }

    private Stream<JsonNode> stream(JsonNode array) {
        Stream.Builder<JsonNode> builder = Stream.builder();
        array.forEach(builder);
        return builder.build();
    }

    @FunctionalInterface
    private interface Loader {
        void load(JsonNode node, boolean create);
    }
}
