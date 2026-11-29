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
}
