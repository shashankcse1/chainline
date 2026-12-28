package com.chainline.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ApiAccess {
    private static final Logger log = LoggerFactory.getLogger(ApiAccess.class);
    private static final Path TOKEN_FILE = Path.of("./data/api-key");

    private final boolean enabled;
    private final byte[] token;

    public ApiAccess(ChainlineProperties properties) {
        this.enabled = properties.isApiAuthEnabled();
        if (!enabled) {
            this.token = new byte[0];
            return;
        }
        String configured = properties.getApiKey();
        String value = configured != null && !configured.isBlank() ? configured.trim() : loadOrCreate();
        this.token = value.getBytes(StandardCharsets.UTF_8);
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean matches(String provided) {
        if (!enabled) {
            return true;
        }
        if (provided == null || provided.isBlank()) {
            return false;
        }
        byte[] candidate = provided.getBytes(StandardCharsets.UTF_8);
        int length = Math.max(token.length, candidate.length);
        byte[] left = new byte[length];
        byte[] right = new byte[length];
        System.arraycopy(token, 0, left, 0, token.length);
        System.arraycopy(candidate, 0, right, 0, candidate.length);
        return MessageDigest.isEqual(left, right) && token.length == candidate.length;
    }

    private String loadOrCreate() {
        try {
            Files.createDirectories(TOKEN_FILE.getParent());
            if (Files.exists(TOKEN_FILE)) {
                String existing = Files.readString(TOKEN_FILE, StandardCharsets.UTF_8).trim();
                if (!existing.isBlank()) {
                    log.info("API authentication is enabled. The key is read from {}", TOKEN_FILE.toAbsolutePath());
                    return existing;
                }
            }
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            String created = HexFormat.of().formatHex(bytes);
            Files.writeString(TOKEN_FILE, created, StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(
                        TOKEN_FILE,
                        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // The filesystem does not support POSIX permissions.
            }
            log.info("API authentication is enabled. A new key was written to {}", TOKEN_FILE.toAbsolutePath());
            return created;
        } catch (IOException ex) {
            throw new IllegalStateException("API key could not be loaded", ex);
        }
    }
}
