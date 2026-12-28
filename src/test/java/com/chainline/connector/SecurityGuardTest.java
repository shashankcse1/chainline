package com.chainline.connector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecurityGuardTest {
    @TempDir
    Path temp;

    @Test
    void rejectsFileSymlinkEscape() throws Exception {
        Path root = temp.resolve("root");
        Path outside = temp.resolve("outside");
        Files.createDirectories(root);
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "hidden");
        Files.createSymbolicLink(root.resolve("link"), outside);

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class, () -> FileConnector.resolve(root, "link/secret.txt"));
        assertTrue(error.getMessage().contains("outside"));
        assertEquals(root.resolve("ok.txt").normalize(), FileConnector.resolve(root, "ok.txt"));
    }

    @Test
    void rejectsUnsafeJdbcUrlsAndSqlComments() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUrls.requireUrl("h2", "jdbc:mysql://localhost/orders"));
        assertThrows(
                IllegalArgumentException.class,
                () -> JdbcUrls.requireUrl("h2", "jdbc:h2:mem:chain;INIT=RUNSCRIPT FROM 'x.sql'"));
        assertEquals(
                "jdbc:h2:mem:extraops;MODE=MySQL;DB_CLOSE_DELAY=-1",
                JdbcUrls.requireUrl("h2", "jdbc:h2:mem:extraops;MODE=MySQL;DB_CLOSE_DELAY=-1"));
    }

    @Test
    void blocksMetadataAndCredentialUrls() {
        assertThrows(IllegalArgumentException.class, () -> OutboundGuard.check(URI.create("http://169.254.169.254/latest")));
        assertThrows(
                IllegalArgumentException.class,
                () -> OutboundGuard.check(URI.create("http://user:pass@127.0.0.1/mock")));
        OutboundGuard.check(URI.create("http://127.0.0.1:43147/mock/orders/1"));
    }

    @Test
    void confinesSftpPathsToTheConfiguredRoot() {
        assertEquals("/inbox/orders/a.json", SftpPaths.confine("/inbox", "orders/a.json"));
        assertThrows(IllegalArgumentException.class, () -> SftpPaths.confine("/inbox", "../etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> SftpPaths.confine("/inbox", "/etc/passwd"));
    }
}
