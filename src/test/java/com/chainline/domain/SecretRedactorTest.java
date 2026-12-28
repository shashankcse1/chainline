package com.chainline.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class SecretRedactorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final SecretRedactor redactor = new SecretRedactor();

    @Test
    void redactsSecretsAndSensitiveHeadersButKeepsBusinessValues() {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("orderId", "1001");
        payload.put("password", "s3cret");
        payload.put("credentials", "riley-secret");
        payload.putObject("headers").put("Authorization", "Bearer abc").put("Accept", "application/json");
        payload.putObject("where").put("value", "c-9");

        var redacted = redactor.redactPayload(payload);

        assertEquals("1001", redacted.path("orderId").asText());
        assertEquals("", redacted.path("password").asText());
        assertTrue(redacted.path("passwordSet").asBoolean());
        assertEquals("", redacted.path("credentials").asText());
        assertTrue(redacted.path("credentialsSet").asBoolean());
        assertFalse(redacted.toString().contains("riley-secret"));
        assertEquals("", redacted.path("headers").path("Authorization").asText());
        assertEquals("application/json", redacted.path("headers").path("Accept").asText());
        assertEquals("c-9", redacted.path("where").path("value").asText());
        assertFalse(redacted.toString().contains("s3cret"));
        assertFalse(redacted.toString().contains("Bearer abc"));
    }

    @Test
    void scrubsSecretValuesCopiedIntoFreeText() {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("password", "s3cret-value");
        payload.put("stdout", "login failed for s3cret-value");

        var redacted = redactor.redactPayload(payload);

        assertEquals("", redacted.path("password").asText());
        assertFalse(redacted.path("stdout").asText().contains("s3cret-value"));
    }
}
