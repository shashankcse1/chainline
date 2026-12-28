package com.chainline.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class EnvSecretsTest {
    @Test
    void resolvesEnvironmentPlaceholders() {
        EnvSecrets secrets = new EnvSecrets();
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode config = mapper.createObjectNode();
        config.put("password", "${HOME}");
        config.put("host", "127.0.0.1");
        String home = System.getenv("HOME");
        assertEquals(home == null ? "" : home, secrets.resolve(config).path("password").asText());
        assertEquals("127.0.0.1", secrets.resolve(config).path("host").asText());
    }
}
