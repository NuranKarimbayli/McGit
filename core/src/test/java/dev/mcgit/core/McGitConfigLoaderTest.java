package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class McGitConfigLoaderTest {

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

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

    // ---- debounced auto-backup config ----

    @Test
    void debounceDefaults() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  url: https://example.com/x.git\n");
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertEquals(McGitConfig.AutoBackupMode.DEBOUNCED, c.autoBackupMode);
        assertEquals(15, c.debounceSettleMinutes);
        assertEquals(5, c.debounceCheckMinutes);
    }

    @Test
    void debounceConfigParsesAndClamps() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                git:
                  auto-backup-mode: "interval"
                  auto-backup-interval-minutes: 30
                  debounce-settle-minutes: -5
                  debounce-check-minutes: 0
                """);
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertEquals(McGitConfig.AutoBackupMode.INTERVAL, c.autoBackupMode);
        assertEquals(30, c.autoBackupIntervalMinutes);
        assertEquals(0, c.debounceSettleMinutes);   // clamped at 0
        assertEquals(1, c.debounceCheckMinutes);    // clamped at >= 1
    }

    @Test
    void unknownAutoBackupModeFallsBackToDebounced() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "git:\n  auto-backup-mode: \"bogus\"\n");
        assertEquals(McGitConfig.AutoBackupMode.DEBOUNCED,
                McGitConfigLoader.loadOrCreate(cfg).config().autoBackupMode);
    }

    // ---- dashboard.nodes ----

    @Test
    void dashboardNodesDefaultEmpty() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  branch: \"servers/lobby\"\n");
        assertTrue(McGitConfigLoader.loadOrCreate(cfg).config()
                .dashboardNodes.isEmpty());
    }

    @Test
    void dashboardNodesParseMapAndStringForms() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                dashboard:
                  nodes:
                    - name: "lobby"
                      branch: "servers/lobby"
                    - "servers/survival"
                    - name: ""
                      branch: ""
                """);
        var nodes = McGitConfigLoader.loadOrCreate(cfg).config().dashboardNodes;
        assertEquals(2, nodes.size());
        assertEquals(new McGitConfig.DashboardNodeSpec("lobby", "servers/lobby"),
                nodes.get(0));
        // Plain string: display name derived from the last path segment.
        assertEquals(new McGitConfig.DashboardNodeSpec("survival", "servers/survival"),
                nodes.get(1));
    }

    // ---- secrets.local.yml overlay ----

    @Test
    void secretsLocalOverridesAndDeepMerges() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                repo:
                  url: "https://example.com/base.git"
                  branch: "servers/a"
                secrets:
                  mode: strict
                  extra-key-patterns: ["foo"]
                git:
                  auto-push: true
                """);
        Files.writeString(dir.resolve("secrets.local.yml"), """
                repo:
                  url: "https://example.com/local.git"
                secrets:
                  mode: raw
                """);

        McGitConfigLoader.LoadResult r = McGitConfigLoader.loadOrCreate(cfg);
        assertTrue(r.localOverridesApplied());
        McGitConfig c = r.config();
        // Overridden scalar wins; untouched siblings survive the deep merge.
        assertEquals("https://example.com/local.git", c.repoUrl);
        assertEquals("servers/a", c.branch);
        assertEquals(McGitConfig.SecretsMode.RAW, c.secretsMode);
        assertEquals(java.util.List.of("foo"), c.extraSecretKeyPatterns);
        assertTrue(c.autoPush);
    }

    @Test
    void secretsLocalOverridesCommitMessageTemplate() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                git:
                  commit-message: "base {branch}"
                """);
        Files.writeString(dir.resolve("secrets.local.yml"), """
                git:
                  commit-message: "local {hostname}"
                """);
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertEquals("local {hostname}", c.commitMessage);
    }

    @Test
    void secretsLocalMissingIsFine() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  branch: \"servers/x\"\n");
        McGitConfigLoader.LoadResult r = McGitConfigLoader.loadOrCreate(cfg);
        assertFalse(r.localOverridesApplied());
        assertEquals("servers/x", r.config().branch);
    }

    @Test
    void malformedSecretsLocalFailsLoudly() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  branch: \"servers/x\"\n");
        Files.writeString(dir.resolve("secrets.local.yml"), "repo: [unclosed\n");
        IOException e = assertThrows(IOException.class,
                () -> McGitConfigLoader.loadOrCreate(cfg));
        assertTrue(e.getMessage().contains("secrets.local.yml"));
    }

    // ---- network coordination (Phase 1) ----

    @Test
    void networkDefaultsToDisabled() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  url: https://example.com/x.git\n");
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertFalse(c.networkEnabled);
        assertEquals("", c.networkJdbcUrl);
        assertEquals("", c.networkPassword);
        assertEquals(5, c.networkHeartbeatSeconds);
        assertEquals(30, c.networkStaleSeconds);
    }

    @Test
    void networkSectionParsesAndClamps() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                network:
                  enabled: true
                  jdbc-url: "jdbc:mysql://db:3306/mcgit"
                  username: "mcgit"
                  password: "s3cret"
                  node-name: "survival-01"
                  heartbeat-seconds: 0
                  stale-seconds: 2
                """);
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertTrue(c.networkEnabled);
        assertEquals("jdbc:mysql://db:3306/mcgit", c.networkJdbcUrl);
        assertEquals("mcgit", c.networkUsername);
        assertEquals("s3cret", c.networkPassword);
        assertEquals("survival-01", c.networkNodeName);
        assertEquals(1, c.networkHeartbeatSeconds);  // clamped >= 1
        assertEquals(5, c.networkStaleSeconds);      // clamped >= 5
        assertEquals(900, c.networkTaskTtlSeconds);  // Phase 2 default
    }

    @Test
    void networkTaskTtlParsesAndClamps() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                network:
                  enabled: true
                  jdbc-url: "jdbc:mysql://db:3306/mcgit"
                  task-ttl-seconds: 30
                """);
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertEquals(60, c.networkTaskTtlSeconds); // clamped >= 60
    }

    @Test
    void networkPasswordEnvRefResolves() {
        // Unset variable -> empty string (same contract as Discord webhook).
        assertEquals("",
                McGitConfigLoader.envRef("${MCGIT_TEST_DEFINITELY_UNSET_VAR}"));
        // Literal values pass through trimmed.
        assertEquals("jdbc:mysql://h/db", McGitConfigLoader.envRef("  jdbc:mysql://h/db  "));
        assertEquals("", McGitConfigLoader.envRef(null));
    }

    @Test
    void networkPasswordInSecretsLocalWins() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                network:
                  enabled: true
                  jdbc-url: "jdbc:mysql://db:3306/mcgit"
                  username: "mcgit"
                  password: "committed-placeholder"
                """);
        Files.writeString(dir.resolve("secrets.local.yml"), """
                network:
                  password: "local-only-secret"
                """);
        McGitConfig c = McGitConfigLoader.loadOrCreate(cfg).config();
        assertEquals("local-only-secret", c.networkPassword);
        assertEquals("mcgit", c.networkUsername); // untouched keys survive merge
    }

    @Test
    void ensureTemplateExtractsOnceAndNeverOverwrites() throws IOException {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, "repo:\n  branch: \"servers/x\"\n");
        McGitConfigLoader.ensureTemplate(cfg, QUIET);
        Path template = dir.resolve("config.template.yml");
        assertTrue(Files.exists(template));
        String first = Files.readString(template);
        assertTrue(first.contains("secrets.local.yml"));

        Files.writeString(template, "# my edits\n");
        McGitConfigLoader.ensureTemplate(cfg, QUIET);
        assertEquals("# my edits\n", Files.readString(template));
    }
}
