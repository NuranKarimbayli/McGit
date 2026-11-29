package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class McGitConfigLoaderTest {

    @TempDir
    Path dir;

    @Test
    void missingFileCreatesDefaultConfig() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        McGitConfigLoader.LoadResult r = McGitConfigLoader.loadOrCreate(cfg);
        assertTrue(r.created());
        assertTrue(Files.exists(cfg));
        assertEquals("servers/default", r.config().branch);
    }

    @Test
    void malformedYamlFailsWithClearIOException() {
        Path cfg = dir.resolve("mcgit.yml");
        assertDoesNotThrow(() -> Files.writeString(cfg, "repo:\n  url: [unclosed\n"));
        IOException e = assertThrows(IOException.class,
                () -> McGitConfigLoader.loadOrCreate(cfg));
        assertTrue(e.getMessage().contains("Invalid mcgit.yml"));
    }

    @Test
    void negativeBackupIntervalIsClampedToZero() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "git:\n  auto-backup-interval-minutes: -5\n");
        McGitConfigLoader.LoadResult r = McGitConfigLoader.loadOrCreate(cfg);
        assertEquals(0, r.config().autoBackupIntervalMinutes);
    }

    @Test
    void missingKeysFallBackToDefaults() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  url: https://example.com/x.git\n");
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertEquals("https://example.com/x.git", c.repoUrl);
        assertEquals("servers/default", c.branch);
        assertEquals(McGitConfig.SecretsMode.STRICT, c.secretsMode);
        assertTrue(c.autoPush);
    }
}
