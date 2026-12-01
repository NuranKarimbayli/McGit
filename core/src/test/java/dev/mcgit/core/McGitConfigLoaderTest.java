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

    @Test
    void defaultAliasesAreGitAndMg() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  url: https://example.com/x.git\n");
        assertEquals(java.util.List.of("git", "mg"),
                McGitConfigLoader.loadOrCreate(cfg).config().commandAliases);
    }

    @Test
    void customAliasesReplaceDefaults() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "commands:\n  aliases: [\"backup\", \"GIT\"]\n");
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertEquals(java.util.List.of("backup", "git"), c.commandAliases);
    }

    @Test
    void emptyAliasesListDisablesAll() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "commands:\n  aliases: []\n");
        assertTrue(McGitConfigLoader.loadOrCreate(cfg).config().commandAliases.isEmpty());
    }

    @Test
    void invalidAliasesAreDropped() {
        assertEquals("git", McGitConfig.Builder.sanitizeAlias(" GIT "));
        assertEquals("my-cmd_2", McGitConfig.Builder.sanitizeAlias("My-Cmd_2"));
        assertNull(McGitConfig.Builder.sanitizeAlias("mcgit"));
        assertNull(McGitConfig.Builder.sanitizeAlias("has space"));
        assertNull(McGitConfig.Builder.sanitizeAlias("bad/slash"));
        assertNull(McGitConfig.Builder.sanitizeAlias("x".repeat(17)));
        assertNull(McGitConfig.Builder.sanitizeAlias(null));
    }

    @Test
    void errorSoundConfigParsesAndNormalizes() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                errors:
                  sound-enabled: true
                  sound: "block-note-block-bass"
                  volume: 0.5
                  pitch: 1.5
                """);
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertTrue(c.errorSoundEnabled);
        assertEquals("BLOCK_NOTE_BLOCK_BASS", c.errorSound);
        assertEquals(0.5f, c.errorSoundVolume);
        assertEquals(1.5f, c.errorSoundPitch);
    }

    @Test
    void errorSoundDefaultsWhenSectionMissing() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  url: https://example.com/x.git\n");
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertTrue(c.errorSoundEnabled);
        assertEquals("ENTITY_VILLAGER_NO", c.errorSound);
        assertEquals(1.0f, c.errorSoundVolume);
        assertEquals(1.0f, c.errorSoundPitch);
    }

    @Test
    void blankSoundNameFallsBackToDefault() {
        assertEquals("ENTITY_VILLAGER_NO", McGitConfigLoader.normalizeSound("  "));
        assertEquals("ENTITY_PLAYER_LEVELUP", McGitConfigLoader.normalizeSound("entity-player-levelup"));
    }
}
