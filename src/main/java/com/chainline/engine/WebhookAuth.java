package com.chainline.engine;

import com.chainline.api.ApiException;
import com.chainline.domain.EnvSecrets;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public class WebhookAuth {
    private final EnvSecrets envSecrets;

    public WebhookAuth(EnvSecrets envSecrets) {
        this.envSecrets = envSecrets;
    }

    public void verify(JsonNode definition, HeaderLookup headers, byte[] rawBody) {
        JsonNode auth = definition.path("trigger").path("webhook").path("auth");
        if (auth.isMissingNode() || auth.isNull() || auth.path("type").asText("").isBlank()) {
            throw new ApiException(401, "Webhook authentication is required");
        }
        if ("none".equalsIgnoreCase(auth.path("type").asText())) {
            return;
        }
        String type = auth.path("type").asText("").toLowerCase(Locale.ROOT);
        String secret = envSecrets.resolveText(auth.path("secret").asText(""));
        if (secret == null || secret.isBlank()) {
            throw new ApiException(401, "Webhook secret is not configured");
        }
        switch (type) {
            case "sharedsecret", "secret", "header" -> verifySharedSecret(auth, headers, secret);
            case "hmac", "signature" -> verifyHmac(auth, headers, rawBody == null ? new byte[0] : rawBody, secret);
            default -> throw new ApiException(400, "Unsupported webhook auth type: " + type);
        }
    }

    private void verifySharedSecret(JsonNode auth, HeaderLookup headers, String secret) {
        String header = auth.path("header").asText("X-Chainline-Secret");
        String provided = headers.get(header);
        if (!constantTimeEquals(secret, provided)) {
            throw new ApiException(401, "Webhook authentication failed");
        }
    }

    private void verifyHmac(JsonNode auth, HeaderLookup headers, byte[] rawBody, String secret) {
        String header = auth.path("header").asText("X-Hub-Signature-256");
        String provided = headers.get(header);
        if (provided == null || provided.isBlank()) {
            throw new ApiException(401, "Webhook authentication failed");
        }
        String prefix = auth.path("prefix").asText("sha256=");
        String signature = provided.startsWith(prefix) ? provided.substring(prefix.length()) : provided;
        String expected = hmacHex(secret, rawBody);
        if (!constantTimeEquals(expected, signature.toLowerCase(Locale.ROOT))) {
            throw new ApiException(401, "Webhook authentication failed");
        }
    }

    static String hmacHex(String secret, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception ex) {
            throw new ApiException(500, "Webhook signature could not be computed");
        }
    }

    private boolean constantTimeEquals(String expected, String provided) {
        if (expected == null || provided == null) {
            return false;
        }
        byte[] left = expected.getBytes(StandardCharsets.UTF_8);
        byte[] right = provided.getBytes(StandardCharsets.UTF_8);
        int length = Math.max(left.length, right.length);
        byte[] paddedLeft = new byte[length];
        byte[] paddedRight = new byte[length];
        System.arraycopy(left, 0, paddedLeft, 0, left.length);
        System.arraycopy(right, 0, paddedRight, 0, right.length);
        return MessageDigest.isEqual(paddedLeft, paddedRight) && left.length == right.length;
    }

    @FunctionalInterface
    public interface HeaderLookup {
        String get(String name);
    }
}
