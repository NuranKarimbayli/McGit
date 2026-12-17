package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link McGitCore#shutdownBackup()} — the backup-on-shutdown
 * feature. Uses auto-push: false so no token/network is needed; commits are
 * verified through the core's own async log().
 */
class McGitCoreTest {

    @TempDir
    Path serverRoot;

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private Path writeConfig(String extraYaml) throws Exception {
        Path cfg = serverRoot.resolve("plugins/McGit/mcgit.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, """
                repo:
                  url: "https://example.invalid/repo.git"
                git:
                  auto-push: false
                """ + extraYaml);
        return cfg;
    }

    private McGitCore startedCore(Path configFile) throws Exception {
        McGitCore core = new McGitCore(serverRoot, configFile, QUIET);
        core.start();
        return core;
    }

    private void seedChange() throws Exception {
        Files.writeString(serverRoot.resolve("server.properties"),
                "server-port=25565\n");
    }

    @Test
    void commitMessageTemplateResolvesPlaceholders() throws Exception {
        McGitCore core = startedCore(writeConfig(
                "  commit-message: \"tpl {branch} {hostname} {worlds-count} {platform} {timestamp}\"\n"));
        core.setEnvSupplier(() -> new EnvSnapshot("testhost", 2, "testplatform"));
        seedChange();

        BackupResult result = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.SUCCESS, result.status());

        List<CommitInfo> commits = core.log(10).get(5, TimeUnit.SECONDS);
        assertEquals(1, commits.size());
        String msg = commits.get(0).message();
        assertTrue(msg.startsWith("tpl servers/default testhost 2 testplatform "), msg);
        assertTrue(msg.matches("tpl servers/default testhost 2 testplatform \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"), msg);
        core.close();
    }

    @Test
    void shutdownBackupCommitsPendingChanges() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();

        BackupResult result = core.shutdownBackup();
        assertNotNull(result);
        assertEquals(BackupResult.Status.SUCCESS, result.status());
        assertFalse(core.lastResult().pushed());

        List<CommitInfo> commits = core.log(10).get(5, TimeUnit.SECONDS);
        assertEquals(1, commits.size());
        core.close();
    }

    @Test
    void shutdownBackupDisabledIsANoOp() throws Exception {
        McGitCore core = startedCore(writeConfig("  backup-on-shutdown: false\n"));
        seedChange();

        assertNull(core.shutdownBackup());
        // No git work should have happened at all.
        assertFalse(Files.isDirectory(serverRoot.resolve(".git")));
        core.close();
    }

    @Test
    void shutdownBackupOnCleanTreeCreatesNoCommit() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();

        // First backup commits everything.
        BackupResult first = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.SUCCESS, first.status());

        // Shutdown backup finds nothing to commit.
        BackupResult second = core.shutdownBackup();
        assertNotNull(second);
        assertEquals(BackupResult.Status.NOTHING_TO_COMMIT, second.status());

        List<CommitInfo> commits = core.log(10).get(5, TimeUnit.SECONDS);
        assertEquals(1, commits.size(), "clean shutdown backup must not add a commit");
        core.close();
    }

    /**
     * A backup already in flight when shutdown begins must be awaited, not
     * duplicated — exactly one commit results and the caller blocks until the
     * slow world-save phase finishes.
     */
    @Test
    void shutdownBackupWaitsForInflightBackup() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();

        // Slow world save keeps the first backup busy for ~300ms.
        core.setWorldSaver(() -> Thread.sleep(300));

        CompletableFuture<BackupResult> inflight = CompletableFuture.supplyAsync(() -> {
            try {
                return core.backupNow().get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        // backupNow() sets the busy flag inside its async pipeline — without
        // this wait, shutdownBackup() can observe busy=false and win the CAS
        // itself, returning ALREADY_RUNNING in ~10ms instead of waiting.
        long busyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!core.isBusy() && System.nanoTime() < busyDeadline) {
            Thread.sleep(5);
        }
        assertTrue(core.isBusy(), "in-flight backup never set the busy flag");

        long start = System.nanoTime();
        BackupResult result = core.shutdownBackup();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertNotNull(result);
        assertTrue(elapsedMs >= 200,
                "shutdownBackup should have waited for the in-flight backup, took " + elapsedMs + "ms");
        assertEquals(BackupResult.Status.SUCCESS, result.status());

        List<CommitInfo> commits = core.log(10).get(5, TimeUnit.SECONDS);
        assertEquals(1, commits.size(), "in-flight + shutdown backup must not double-commit");
        core.close();
        inflight.get(5, TimeUnit.SECONDS);
    }

    @Test
    void shutdownBackupBeforeStartIsNull() throws Exception {
        McGitCore core = new McGitCore(serverRoot, writeConfig(""), QUIET);
        assertNull(core.shutdownBackup());
    }

    /**
     * BackupListener receives phases in order and a terminal result — the
     * contract the Bukkit BossBar UI depends on. Phases arrive from the git
     * worker thread, so the collector must be thread-safe.
     */
    @Test
    void backupEmitsPhasesInOrderThenResult() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.setWorldSaver(() -> { }); // SAVING_WORLDS phase

        List<BackupPhase> phases = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        List<BackupResult> results = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        core.setBackupListener(new BackupListener() {
            public void onPhase(BackupPhase phase) { phases.add(phase); }
            public void onResult(BackupResult result) { results.add(result); }
        });

        BackupResult result = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.SUCCESS, result.status());

        // auto-push is off in this config, so PUSHING is correctly absent.
        assertEquals(List.of(
                BackupPhase.SAVING_WORLDS,
                BackupPhase.STAGING,
                BackupPhase.COMMITTING,
                BackupPhase.COMPLETED),
                phases, "phase order must match the backup pipeline");
        assertEquals(1, results.size());
        assertEquals(result, results.get(0));
        core.close();
    }

    /**
     * A world-save failure happens AFTER SAVING_WORLDS is emitted but BEFORE
     * the async pipeline runs — it must still deliver the terminal FAILED
     * phase + result, or BossBar/Discord listeners hang forever.
     */
    @Test
    void worldSaveFailureEmitsFailedPhaseAndResult() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.setWorldSaver(() -> {
            throw new RuntimeException("disk full");
        });

        List<BackupPhase> phases = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        List<BackupResult> results = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        core.setBackupListener(new BackupListener() {
            public void onPhase(BackupPhase phase) { phases.add(phase); }
            public void onResult(BackupResult result) { results.add(result); }
        });

        BackupResult r = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.FAILED, r.status());
        assertTrue(r.detail() != null && r.detail().contains("world save failed"),
                "detail must name the failure: " + r.detail());
        assertEquals(List.of(BackupPhase.SAVING_WORLDS, BackupPhase.FAILED), phases,
                "listeners must see a terminal FAILED phase, not hang on SAVING_WORLDS");
        assertEquals(1, results.size());
        assertEquals(r, results.get(0));
        core.close();
    }

    // ---- path-scoped backup (/mcgit backup <path>) ----

    private void seedScopedTree() throws Exception {
        Files.createDirectories(serverRoot.resolve("plugins/Essentials"));
        Files.writeString(serverRoot.resolve("plugins/Essentials/config.yml"),
                "nickname: \"&6Admin\"\n");
        Files.writeString(serverRoot.resolve("server.properties"),
                "server-port=25565\n");
    }

    @Test
    void scopedBackupCommitsOnlyTheGivenPath() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedScopedTree();

        BackupResult result = core.backupNow(dev.mcgit.core.BackupTrigger.MANUAL,
                null, List.of("plugins/Essentials")).get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.SUCCESS, result.status());

        // The out-of-scope file must still be uncommitted.
        List<GitService.FileDiff> remaining = core.diff().get(5, TimeUnit.SECONDS);
        assertTrue(remaining.stream().anyMatch(d -> d.path().equals("server.properties")),
                "out-of-scope change must remain uncommitted: " + remaining);
        assertFalse(remaining.stream().anyMatch(d -> d.path().startsWith("plugins/Essentials")),
                "scoped path must be fully committed: " + remaining);

        // And it lands in history.
        List<CommitInfo> commits = core.log(10).get(5, TimeUnit.SECONDS);
        assertEquals(1, commits.size());
        core.close();
    }

    @Test
    void scopedBackupSingleFile() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedScopedTree();

        BackupResult result = core.backupNow(dev.mcgit.core.BackupTrigger.MANUAL,
                null, List.of("plugins/Essentials/config.yml")).get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.SUCCESS, result.status());

        List<GitService.FileDiff> remaining = core.diff().get(5, TimeUnit.SECONDS);
        assertTrue(remaining.stream().anyMatch(d -> d.path().equals("server.properties")));
        core.close();
    }

    @Test
    void scopedBackupRejectsBadPaths() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedScopedTree();

        for (String bad : List.of("../escape", "plugins/../../etc", ".git",
                ".git/config", "plugins/x/.git/config", "a/./b",
                "weird*name", "C:/temp", "does/not/exist", "")) {
            BackupResult r = core.backupNow(dev.mcgit.core.BackupTrigger.MANUAL,
                    null, List.of(bad)).get(10, TimeUnit.SECONDS);
            assertEquals(BackupResult.Status.FAILED, r.status(),
                    "path should be rejected: '" + bad + "'");
        }
        assertFalse(Files.isDirectory(serverRoot.resolve(".git")),
                "rejected paths must not initialize a repo");
        core.close();
    }

    @Test
    void scopedBackupNothingToCommitWhenClean() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedScopedTree();
        core.backupNow().get(10, TimeUnit.SECONDS); // commit everything

        BackupResult r = core.backupNow(dev.mcgit.core.BackupTrigger.MANUAL,
                null, List.of("plugins/Essentials")).get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.NOTHING_TO_COMMIT, r.status());
        core.close();
    }

    @Test
    void scopedBackupSplitsJoinedMultiPathArg() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedScopedTree();

        // Simulates `/mcgit backup plugins/Essentials server.properties` —
        // the router joins args into one string; it is split into separate
        // paths because no single "a b" path exists.
        BackupResult result = core.backupNow(dev.mcgit.core.BackupTrigger.MANUAL,
                null, List.of("plugins/Essentials server.properties"))
                .get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.SUCCESS, result.status());

        List<GitService.FileDiff> remaining = core.diff().get(5, TimeUnit.SECONDS);
        assertFalse(remaining.stream().anyMatch(d -> d.path().equals("server.properties")
                        || d.path().startsWith("plugins/Essentials")),
                "both split paths must be committed: " + remaining);
        core.close();
    }

    @Test
    void suggestPathsListsRootEntries() throws Exception {
        McGitCore core = new McGitCore(serverRoot, writeConfig(""), QUIET);
        Files.createDirectories(serverRoot.resolve("plugins/Essentials"));
        Files.writeString(serverRoot.resolve("bukkit.yml"), "settings: {}\n");

        List<String> all = core.suggestPaths("");
        assertTrue(all.contains("plugins/"), "dirs get trailing slash: " + all);
        assertTrue(all.contains("bukkit.yml"));
        assertFalse(all.contains(".git/"));

        List<String> filtered = core.suggestPaths("plu");
        assertEquals(List.of("plugins/"), filtered);

        List<String> nested = core.suggestPaths("plugins/");
        assertTrue(nested.contains("plugins/Essentials/"),
                "nested completion: " + nested);
        core.close();
    }

    // ---- pre-flight config validation (missing/invalid repo.url) ----

    private Path writeConfigNoRepoUrl() throws Exception {
        Path cfg = serverRoot.resolve("plugins/McGit/mcgit.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, """
                repo:
                  branch: "servers/default"
                git:
                  auto-push: false
                """);
        return cfg;
    }

    /**
     * Missing repo.url must fail BEFORE the world-save phase and before any
     * BackupPhase emission — otherwise the BossBar shows a fake "saving
     * worlds" countdown that instantly flips to Failed.
     */
    @Test
    void missingRepoUrlFailsBeforeWorldSaveAndPhases() throws Exception {
        McGitCore core = startedCore(writeConfigNoRepoUrl());
        seedChange();

        java.util.concurrent.atomic.AtomicBoolean saverRan =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        core.setWorldSaver(() -> saverRan.set(true));

        List<BackupPhase> phases = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        List<BackupResult> results = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        core.setBackupListener(new BackupListener() {
            public void onPhase(BackupPhase phase) { phases.add(phase); }
            public void onResult(BackupResult result) { results.add(result); }
        });

        BackupResult r = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.FAILED, r.status());
        assertTrue(r.detail() != null && r.detail().contains("repo.url"),
                "detail must name the missing key: " + r.detail());
        assertFalse(saverRan.get(), "world saver must not run for a config that cannot back up");
        assertTrue(phases.isEmpty(), "no progress phases may be emitted: " + phases);
        assertFalse(Files.isDirectory(serverRoot.resolve(".git")),
                "no repo may be initialized for a config that cannot back up");
        core.close();
    }

    @Test
    void unsupportedRepoUrlSchemeFailsFast() throws Exception {
        Path cfg = serverRoot.resolve("plugins/McGit/mcgit.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, """
                repo:
                  url: "notaurl"
                git:
                  auto-push: false
                """);
        McGitCore core = startedCore(cfg);
        seedChange();

        java.util.concurrent.atomic.AtomicBoolean saverRan =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        core.setWorldSaver(() -> saverRan.set(true));

        BackupResult r = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.FAILED, r.status());
        assertTrue(r.detail() != null && r.detail().contains("scheme"),
                "detail must name the scheme problem: " + r.detail());
        assertFalse(saverRan.get());
        assertFalse(Files.isDirectory(serverRoot.resolve(".git")));
        core.close();
    }

    // ---- /mcgit doctor ----

    @Test
    void doctorReportsNoRepoBeforeFirstBackup() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        DoctorReport report = core.doctor().get(10, TimeUnit.SECONDS);
        assertFalse(report.repoExists());
        core.close();
    }

    @Test
    void doctorReportsAuditAfterBackup() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        DoctorReport report = core.doctor().get(10, TimeUnit.SECONDS);
        assertTrue(report.repoExists());
        assertTrue(report.gitDirBytes() > 0);
        assertEquals("servers/default", report.branch());
        // No remote tracking ref in this test repo → unknown, not zero.
        assertNull(report.unpushedCommits());
        core.close();
    }

    // ---- /mcgit dashboard ----

    @Test
    void dashboardListsLocalNodeWithTip() throws Exception {
        McGitCore core = startedCore(writeConfig("""
                dashboard:
                  nodes:
                    - "servers/lobby"
                """));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        var nodes = core.dashboard().get(10, TimeUnit.SECONDS);
        assertEquals(2, nodes.size());
        DashboardNode local = nodes.get(0);
        assertTrue(local.local());
        assertEquals("servers/default", local.branch());
        assertNotNull(local.tip());
        // Configured remote node: no such branch → empty tip, not an error.
        DashboardNode remote = nodes.get(1);
        assertFalse(remote.local());
        assertEquals("servers/lobby", remote.branch());
        assertNull(remote.tip());
        core.close();
    }

    @Test
    void dashboardEmptyBeforeFirstBackup() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        assertTrue(core.dashboard().get(10, TimeUnit.SECONDS).isEmpty());
        core.close();
    }

    // ---- restore staging dir ----

    /**
     * Two restores inside the same second must not collide on the
     * yyyyMMdd-HHmmss stamp — the second gets a -N suffix.
     */
    @Test
    void restoreSameSecondGetsUniqueDirs() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        var r1 = core.restore("HEAD").get(10, TimeUnit.SECONDS);
        var r2 = core.restore("HEAD").get(10, TimeUnit.SECONDS);
        assertTrue(r1.ok(), r1.detail());
        assertTrue(r2.ok(), r2.detail());
        assertNotNull(r1.dir());
        assertNotNull(r2.dir());
        assertNotEquals(r1.dir(), r2.dir(),
                "same-second restores must use distinct staging dirs");
        assertTrue(Files.isDirectory(r1.dir()));
        assertTrue(Files.isDirectory(r2.dir()));
        core.close();
    }

    // ---- config warnings (startup/reload validation) ----

    @Test
    void configWarningsFlagsMissingRepoUrl() throws Exception {
        McGitCore core = startedCore(writeConfigNoRepoUrl());
        List<McGitCore.ConfigWarning> ws = core.configWarnings();
        assertTrue(ws.stream().anyMatch(w -> w.key().equals("missing-url")),
                "expected missing-url warning: " + ws);
        core.close();
    }

    @Test
    void configWarningsFlagsRawSecretsMode() throws Exception {
        McGitCore core = startedCore(writeConfig("secrets:\n  mode: raw\n"));
        List<McGitCore.ConfigWarning> ws = core.configWarnings();
        assertTrue(ws.stream().anyMatch(w -> w.key().equals("raw-mode")),
                "expected raw-mode warning: " + ws);
        core.close();
    }

    @Test
    void configWarningsFlagsSharedDefaultBranch() throws Exception {
        Path cfg = serverRoot.resolve("plugins/McGit/mcgit.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, """
                repo:
                  url: "https://example.invalid/repo.git"
                  branch: "main"
                git:
                  auto-push: false
                """);
        McGitCore core = startedCore(cfg);
        List<McGitCore.ConfigWarning> ws = core.configWarnings();
        assertTrue(ws.stream().anyMatch(w -> w.key().equals("generic-branch")),
                "expected generic-branch warning: " + ws);
        core.close();
    }

    @Test
    void configWarningsCleanForSaneConfig() throws Exception {
        Path cfg = serverRoot.resolve("plugins/McGit/mcgit.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, """
                repo:
                  url: "https://example.invalid/repo.git"
                  branch: "servers/lobby"
                git:
                  auto-push: false
                """);
        McGitCore core = startedCore(cfg);
        assertTrue(core.configWarnings().isEmpty(),
                "sane config must not warn: " + core.configWarnings());
        core.close();
    }

    // ---- /mcgit backup --dry-run ----

    @Test
    void dryRunReportsNoRepoBeforeFirstBackup() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        McGitCore.DryRunReport r = core.dryRun(null).get(10, TimeUnit.SECONDS);
        assertFalse(r.repoExists());
        core.close();
    }

    @Test
    void dryRunShowsPendingChangesWithoutCommitting() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        Files.writeString(serverRoot.resolve("server.properties"),
                "server-port=25566\nmotd=hi\n");
        McGitCore.DryRunReport r = core.dryRun(null).get(10, TimeUnit.SECONDS);
        assertNull(r.error());
        assertTrue(r.diffs().stream()
                        .anyMatch(d -> d.path().equals("server.properties")),
                "dry run must list the pending change: " + r.diffs());

        // Read-only: history still has exactly the one real commit.
        assertEquals(1, core.log(10).get(5, TimeUnit.SECONDS).size(),
                "dry run must not create a commit");
        core.close();
    }

    @Test
    void dryRunCountsMaskedSecretValues() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        Files.createDirectories(serverRoot.resolve("plugins/Essentials"));
        Files.writeString(serverRoot.resolve("plugins/Essentials/config.yml"),
                "motd: hi\npassword: hunter2\n");
        McGitCore.DryRunReport r = core.dryRun(null).get(10, TimeUnit.SECONDS);
        assertTrue(r.redactedValues() >= 1,
                "expected masked secrets in preview, got " + r.redactedValues());
        core.close();
    }

    @Test
    void dryRunHonorsPathScope() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedScopedTree();
        core.backupNow().get(10, TimeUnit.SECONDS);

        Files.writeString(serverRoot.resolve("plugins/Essentials/config.yml"),
                "nickname: \"&cMod\"\n");
        Files.writeString(serverRoot.resolve("server.properties"),
                "server-port=25566\n");

        McGitCore.DryRunReport r = core.dryRun(List.of("plugins/Essentials"))
                .get(10, TimeUnit.SECONDS);
        assertNull(r.error());
        assertTrue(r.diffs().stream()
                        .allMatch(d -> d.path().startsWith("plugins/Essentials")),
                "scoped dry run must not list out-of-scope files: " + r.diffs());
        assertFalse(r.diffs().isEmpty());
        core.close();
    }

    @Test
    void dryRunRejectsBadPathsLikeBackup() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        McGitCore.DryRunReport r = core.dryRun(List.of("../escape"))
                .get(10, TimeUnit.SECONDS);
        assertNotNull(r.error(), "traversal must be rejected like backupNow");
        core.close();
    }

    // ---- restore.* retention ----

    @Test
    void restorePrunesOldestDirsBeyondMaxDirs() throws Exception {
        McGitCore core = startedCore(writeConfig("restore:\n  max-dirs: 1\n"));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        var r1 = core.restore("HEAD").get(10, TimeUnit.SECONDS);
        var r2 = core.restore("HEAD").get(10, TimeUnit.SECONDS);
        var r3 = core.restore("HEAD").get(10, TimeUnit.SECONDS);
        assertTrue(r1.ok() && r2.ok() && r3.ok());

        // Exactly `max-dirs` restore dirs may remain, and the newest
        // restore's dir must be one of them. (A pruned timestamp name can
        // legitimately be reused by a later restore, so don't assert on
        // the old result paths themselves.)
        List<String> remaining;
        try (java.util.stream.Stream<Path> ls = Files.list(serverRoot.resolve("backups"))) {
            remaining = ls.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith("restore-")).sorted().toList();
        }
        assertEquals(1, remaining.size(),
                "max-dirs=1 must leave exactly one restore dir: " + remaining);
        assertEquals(r3.dir().getFileName().toString(), remaining.get(0),
                "the surviving dir must be the newest restore's");
        core.close();
    }

    // ---- plugin-dir token.local (auto-create + resolution + gitignore) ----

    private Path pluginTokenFile() {
        // writeConfig() places mcgit.yml in plugins/McGit/ → that IS the
        // plugin data dir on every adapter.
        return serverRoot.resolve("plugins/McGit/token.local");
    }

    @Test
    void pluginTokenFileAutoCreatedEmpty() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        Path token = pluginTokenFile();
        assertTrue(Files.isRegularFile(token),
                "token.local must be auto-created in the plugin data dir");
        assertEquals("", Files.readString(token).trim(),
                "auto-created token file must start empty");
        core.close();
    }

    @Test
    void pluginTokenFilePreservesExistingContent() throws Exception {
        Path cfg = writeConfig("");
        Path token = pluginTokenFile();
        Files.createDirectories(token.getParent());
        Files.writeString(token, "ghp_existing_token\n");

        McGitCore core = startedCore(cfg);
        assertEquals("ghp_existing_token", Files.readString(token).trim(),
                "an existing token file must never be overwritten");
        core.close();
    }

    @Test
    void pluginTokenFileRecreatedOnReloadIfMissing() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        Path token = pluginTokenFile();
        assertTrue(Files.isRegularFile(token));
        Files.delete(token);
        core.close();

        // A reload builds a fresh core → start() → ensurePluginTokenFile().
        McGitCore core2 = startedCore(writeConfig(""));
        assertTrue(Files.isRegularFile(token),
                "reload must recreate a missing token.local");
        core2.close();
    }

    @Test
    void resolveTokenPrefersPluginDirOverRoot() throws Exception {
        Path cfg = writeConfig("");
        Files.writeString(pluginTokenFile(), "plugin_tok\n");
        Files.writeString(serverRoot.resolve("token.local"), "root_tok\n");

        McGitCore core = startedCore(cfg);
        assertEquals("plugin_tok", core.resolveToken(core.config()),
                "plugin-dir token.local must win over the legacy root file");
        core.close();
    }

    @Test
    void resolveTokenFallsBackToRootWhenPluginFileEmptyOrMissing() throws Exception {
        Path cfg = writeConfig("");
        Files.writeString(serverRoot.resolve("token.local"), "root_tok\n");

        McGitCore core = startedCore(cfg);
        // start() auto-created an EMPTY plugin token.local — it must be
        // skipped so the legacy root file still resolves.
        assertEquals("", Files.readString(pluginTokenFile()).trim());
        assertEquals("root_tok", core.resolveToken(core.config()),
                "empty plugin token.local must fall back to root token.local");
        core.close();
    }

    @Test
    void pluginTokenFileNeverCommitted() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        Path token = pluginTokenFile();
        Files.writeString(token, "ghp_supersecret\n");
        seedChange();
        BackupResult r = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.SUCCESS, r.status());

        String gi = Files.readString(serverRoot.resolve(".gitignore"));
        assertTrue(gi.contains("**/token.local"),
                "managed .gitignore must cover the plugin-dir token file");

        // If token.local had been committed, editing it would surface as a
        // modification; an ignored file stays invisible to status/diff.
        Files.writeString(token, "ghp_supersecret_v2\n");
        List<GitService.FileDiff> diffs = core.diff().get(5, TimeUnit.SECONDS);
        assertTrue(diffs.stream().noneMatch(
                        d -> d.path().equals("plugins/McGit/token.local")),
                "token.local must never enter the commit pipeline: " + diffs);
        core.close();
    }

    // ---- loader warnings (invalid enum values) ----

    @Test
    void configWarningsFlagsInvalidSecretsMode() throws Exception {
        McGitCore core = startedCore(writeConfig("secrets:\n  mode: bogus\n"));
        List<McGitCore.ConfigWarning> ws = core.configWarnings();
        assertTrue(ws.stream().anyMatch(w -> w.key().equals("bad-secrets-mode")),
                "expected bad-secrets-mode warning: " + ws);
        // The fallback is strict — the dangerous direction is covered too.
        assertEquals(McGitConfig.SecretsMode.STRICT, core.config().secretsMode);
        core.close();
    }

    @Test
    void configWarningsFlagsInvalidAutoBackupMode() throws Exception {
        // Two-space indent continues the git: block from writeConfig().
        McGitCore core = startedCore(writeConfig("  auto-backup-mode: bogus\n"));
        List<McGitCore.ConfigWarning> ws = core.configWarnings();
        assertTrue(ws.stream().anyMatch(w -> w.key().equals("bad-auto-mode")),
                "expected bad-auto-mode warning: " + ws);
        assertEquals(McGitConfig.AutoBackupMode.DEBOUNCED,
                core.config().autoBackupMode);
        core.close();
    }

    // ---- backup pre-flight validation ----

    @Test
    void backupFailsFastOnInvalidBranchName() throws Exception {
        Path cfg = serverRoot.resolve("plugins/McGit/mcgit.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, """
                repo:
                  url: "https://example.invalid/repo.git"
                  branch: "bad branch"
                git:
                  auto-push: false
                """);
        McGitCore core = startedCore(cfg);
        seedChange();

        BackupResult r = core.backupNow().get(10, TimeUnit.SECONDS);
        assertEquals(BackupResult.Status.FAILED, r.status());
        assertTrue(r.detail() != null && r.detail().contains("branch"),
                "expected branch validation error, got: " + r.detail());
        // Must fail BEFORE any git work — no repository should be created.
        assertFalse(Files.isDirectory(serverRoot.resolve(".git")),
                "invalid branch must not initialize a repository");
        core.close();
    }

    // ---- tab-completion safety ----

    @Test
    void suggestPathsSkipsGitDirCaseInsensitively() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        // Windows filesystems are case-insensitive: a stray ".Git" dir must
        // be hidden from completion exactly like a real ".git".
        Files.createDirectories(serverRoot.resolve(".Git/objects"));
        Files.writeString(serverRoot.resolve("visible.txt"), "x\n");

        List<String> all = core.suggestPaths("");
        assertTrue(all.stream().noneMatch(s -> s.toLowerCase().contains(".git")),
                ".git variants must never be suggested: " + all);
        assertTrue(all.contains("visible.txt"), "regular files still suggested: " + all);
        core.close();
    }

    @Test
    void resolveTokenRejectsPathTraversal() throws Exception {
        Path cfg = serverRoot.resolve("plugins/McGit/mcgit.yml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, """
                repo:
                  url: "https://example.invalid/repo.git"
                token:
                  env-var: "MCGIT_TEST_DEFINITELY_UNSET"
                  file: "../escape.token"
                git:
                  auto-push: false
                """);
        // A token file OUTSIDE the allowed roots must never be read.
        Files.writeString(serverRoot.resolve("..").resolve("escape.token"),
                "ghp_escape\n");
        Files.writeString(serverRoot.resolve("plugins").resolve("escape.token"),
                "ghp_escape2\n");

        McGitCore core = startedCore(cfg);
        assertNull(core.resolveToken(core.config()),
                "token.file traversal outside plugin dir and server root must be ignored");
        core.close();
    }

    // ---- concurrent restores ----

    /**
     * The same-second stamp collision the sequential test can't hit: two
     * restores submitted back-to-back must still land in distinct dirs —
     * the uniqueness check runs serialized on the git thread.
     */
    @Test
    void concurrentRestoresGetUniqueDirs() throws Exception {
        McGitCore core = startedCore(writeConfig(""));
        seedChange();
        core.backupNow().get(10, TimeUnit.SECONDS);

        var f1 = core.restore("HEAD");
        var f2 = core.restore("HEAD");
        var r1 = f1.get(10, TimeUnit.SECONDS);
        var r2 = f2.get(10, TimeUnit.SECONDS);
        assertTrue(r1.ok(), r1.detail());
        assertTrue(r2.ok(), r2.detail());
        assertNotEquals(r1.dir(), r2.dir(),
                "concurrent restores must not share a staging dir");
        core.close();
    }
}
