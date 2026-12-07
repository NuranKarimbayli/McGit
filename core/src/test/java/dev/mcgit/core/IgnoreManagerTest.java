package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class IgnoreManagerTest {

    @TempDir
    Path dir;

    @Test
    void defaultsExcludeWorldsJarsAndSecrets() {
        List<String> patterns = IgnoreManager.managedPatterns(McGitConfig.defaults());
        assertTrue(patterns.contains("world*/"));
        assertTrue(patterns.contains("plugins/**/*.jar"));
        assertTrue(patterns.contains("token.local"));
        // '**/' variant covers the auto-created plugins/McGit/token.local.
        assertTrue(patterns.contains("**/token.local"));
        assertTrue(patterns.contains("config.local.yml"));
        assertTrue(patterns.contains("secrets.local.yml"));
    }

    @Test
    void defaultsExcludeServerRuntimeArtifacts() {
        // Regression: server.jar (58 MB) and Paper's libraries/ were being
        // committed before these patterns existed.
        List<String> patterns = IgnoreManager.managedPatterns(McGitConfig.defaults());
        for (String p : List.of("/*.jar", "libraries/", "versions/", ".paper/", "forwarding.secret")) {
            assertTrue(patterns.contains(p), "missing default ignore: " + p);
        }
    }

    @Test
    void tokenFilePatternSkippedForUnsafePaths() {
        McGitConfig cfg = McGitConfig.builder()
                .tokenFile("C:\\secrets\\token.txt").build();
        assertFalse(IgnoreManager.managedPatterns(cfg).contains("C:\\secrets\\token.txt"));

        McGitConfig nested = McGitConfig.builder()
                .tokenFile("plugins/McGit/token.local").build();
        assertTrue(IgnoreManager.managedPatterns(nested).contains("plugins/McGit/token.local"));
    }

    @Test
    void togglesRespectConfig() {
        McGitConfig cfg = McGitConfig.builder()
                .trackWorlds(true).trackPluginJars(true).build();
        List<String> patterns = IgnoreManager.managedPatterns(cfg);
        assertFalse(patterns.contains("world*/"));
        assertFalse(patterns.contains("plugins/**/*.jar"));
    }

    @Test
    void ensureCreatesGitignore() throws IOException {
        assertTrue(IgnoreManager.ensure(dir, McGitConfig.defaults()));
        String content = Files.readString(IgnoreManager.gitignorePath(dir));
        assertTrue(content.contains(IgnoreManager.BEGIN_MARKER));
        assertTrue(content.contains(IgnoreManager.END_MARKER));
        assertTrue(content.contains("world*/"));
    }

    @Test
    void ensurePreservesUserContentAndIsIdempotent() throws IOException {
        Path gi = IgnoreManager.gitignorePath(dir);
        Files.writeString(gi, "# my own rules\n*.tmp\n");

        assertTrue(IgnoreManager.ensure(dir, McGitConfig.defaults()));
        String once = Files.readString(gi);
        assertTrue(once.contains("*.tmp"));
        assertTrue(once.contains("world*/"));

        assertFalse(IgnoreManager.ensure(dir, McGitConfig.defaults()));
        assertEquals(once, Files.readString(gi));
    }

    @Test
    void managedBlockUpdatesWhenConfigChanges() throws IOException {
        Path gi = IgnoreManager.gitignorePath(dir);
        IgnoreManager.ensure(dir, McGitConfig.defaults());

        McGitConfig trackAll = McGitConfig.builder()
                .trackWorlds(true).trackPluginJars(true).build();
        assertTrue(IgnoreManager.ensure(dir, trackAll));
        String content = Files.readString(gi);
        assertFalse(content.contains("world*/"));
        assertFalse(content.contains("plugins/**/*.jar"));
    }
}
