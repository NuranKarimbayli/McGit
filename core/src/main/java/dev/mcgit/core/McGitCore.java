package dev.mcgit.core;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Platform-agnostic entry point for McGit. Each adapter (Bukkit, Velocity,
 * BungeeCord) instantiates one of these, wires its {@link McGitLogger} and
 * optional {@link WorldSaver}, and calls {@link #backupNow()} /
 * {@link #status()} / {@link #shutdown()}.
 *
 * <p>Threading contract:
 * <ul>
 *   <li>{@link #backupNow()} may be called from any thread, but adapters
 *       should call it from their main thread so {@link WorldSaver} runs
 *       safely.</li>
 *   <li>All git I/O happens on a single dedicated daemon thread — the server
 *       tick thread is never blocked by JGit.</li>
 *   <li>{@link #shutdown()} must be called on plugin disable; it stops
 *       accepting work, lets a running backup finish briefly, then forces
 *       termination so {@code /stop} cannot corrupt a commit.</li>
 * </ul>
 */
public final class McGitCore implements Closeable {

    private static final long SHUTDOWN_AWAIT_SECONDS = 15;
    /** Max seconds shutdownBackup() blocks waiting for the git thread. */
    private static final long SHUTDOWN_BACKUP_AWAIT_SECONDS = 12;

    private final Path serverRoot;
    private final Path configFile;
    private final McGitLogger logger;

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile boolean started = false;
    private volatile boolean shutdown = false;

    private volatile McGitConfig config;
    private volatile SecretsScrubber scrubber;
    private volatile GitService gitService;
    private volatile WorldSaver worldSaver;
    private volatile ExecutorService executor;
    private volatile BackupResult lastResult;
    private final java.util.List<BackupListener> backupListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Trigger/stats of the in-flight or most recent backup (single backup at a time). */
    private volatile BackupTrigger activeTrigger = BackupTrigger.MANUAL;
    private volatile BackupStats activeStats = BackupStats.EMPTY;
    /** Custom commit message for the in-flight backup ({@code /mcgit commit -m}). */
    private volatile String activeCommitMessage;
    private volatile long submittedNanos;

    public McGitCore(Path serverRoot, Path configFile, McGitLogger logger) {
        this.serverRoot = serverRoot;
        this.configFile = configFile;
        this.logger = logger;
    }

    /** Optional: persist worlds before each backup (backend servers only). */
    public void setWorldSaver(WorldSaver worldSaver) {
        this.worldSaver = worldSaver;
    }

    /** Replaces all backup listeners (progress/result callbacks for UIs). */
    public void setBackupListener(BackupListener backupListener) {
        backupListeners.clear();
        if (backupListener != null) {
            backupListeners.add(backupListener);
        }
    }

    /** Adds a backup listener alongside existing ones (BossBar + Discord, …). */
    public void addBackupListener(BackupListener backupListener) {
        if (backupListener != null) {
            backupListeners.add(backupListener);
        }
    }

    private void emitPhase(BackupPhase phase) {
        for (BackupListener l : backupListeners) {
            try {
                l.onPhase(phase);
            } catch (Throwable t) {
                logger.warn("BackupListener.onPhase failed: " + t);
            }
        }
    }

    private void emitResult(BackupResult r) {
        for (BackupListener l : backupListeners) {
            try {
                l.onResult(r);
            } catch (Throwable t) {
                logger.warn("BackupListener.onResult failed: " + t);
            }
        }
    }

    /** Loads config (creating mcgit.yml on first run) and starts the git thread. */
    public synchronized void start() throws IOException {
        if (started) {
            return;
        }
        if (serverRoot == null) {
            throw new IOException("serverRoot is null — plugin data directory layout is unsupported");
        }
        McGitConfigLoader.LoadResult loaded = McGitConfigLoader.loadOrCreate(configFile);
        this.config = loaded.config();
        if (loaded.created()) {
            logger.info("Created default config at " + configFile
                    + " — set repo.url and repo.branch before the first backup.");
        }
        try {
            this.scrubber = new SecretsScrubber(config);
        } catch (RuntimeException e) {
            logger.warn("Invalid secrets.extra-key-patterns (" + e.getMessage()
                    + ") — falling back to built-in patterns only.");
            this.scrubber = new SecretsScrubber(McGitConfig.builder()
                    .secretsMode(config.secretsMode).build());
        }
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mcgit-git");
            t.setDaemon(true);
            return t;
        });
        this.started = true;
        logger.info("McGit core started (branch=" + config.branch
                + ", secrets=" + config.secretsMode + ")");
    }

    public boolean isStarted() {
        return started && !shutdown;
    }

    public boolean isBusy() {
        return busy.get();
    }

    public McGitConfig config() {
        return config;
    }

    /** Active secret scrubber — used by listeners that render git-derived text. */
    public SecretsScrubber secretsScrubber() {
        return scrubber;
    }

    public BackupResult lastResult() {
        return lastResult;
    }

    /**
     * Runs a full backup: world save (sync, caller's thread) → gitignore →
     * branch checkout → stage+scrub+commit → push, all async on the git thread.
     *
     * <p>Returns immediately with a future; the result is also stored in
     * {@link #lastResult()}.
     */
    public CompletableFuture<BackupResult> backupNow() {
        return backupNow(BackupTrigger.MANUAL);
    }

    /**
     * As {@link #backupNow()} but records {@code trigger} on the resulting
     * {@link BackupResult} for listeners (Discord notifications, logs).
     */
    public CompletableFuture<BackupResult> backupNow(BackupTrigger trigger) {
        return backupNow(trigger, null);
    }

    /**
     * As {@link #backupNow(BackupTrigger)} but uses {@code commitMessage}
     * verbatim (secret-scrubbed) instead of the {@code commit-message}
     * template. {@code null}/blank falls back to the template.
     */
    public CompletableFuture<BackupResult> backupNow(BackupTrigger trigger,
                                                     String commitMessage) {
        if (!isStarted()) {
            return CompletableFuture.completedFuture(BackupResult.of(BackupResult.Status.SHUTTING_DOWN));
        }
        if (!busy.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(BackupResult.of(BackupResult.Status.ALREADY_RUNNING));
        }
        // Set only after winning the busy flag — an in-flight backup must
        // never pick up a message meant for a rejected concurrent run.
        activeCommitMessage = commitMessage;
        activeTrigger = trigger != null ? trigger : BackupTrigger.MANUAL;
        activeStats = BackupStats.EMPTY;
        submittedNanos = System.nanoTime();
        try {
            if (worldSaver != null) {
                emitPhase(BackupPhase.SAVING_WORLDS);
                worldSaver.saveAll();
            }
        } catch (Throwable t) {
            busy.set(false);
            logger.error("World save failed — backup aborted", t);
            return CompletableFuture.completedFuture(
                    BackupResult.of(BackupResult.Status.FAILED, "world save failed: " + t));
        }
        CompletableFuture<BackupResult> future;
        try {
            future = CompletableFuture
                    .supplyAsync(this::doBackup, executor)
                    .handle((result, error) -> {
                        BackupResult base = error != null
                                ? BackupResult.of(BackupResult.Status.FAILED, String.valueOf(error))
                                : result;
                        BackupResult r = base.withMeta(activeTrigger, activeStats,
                                (System.nanoTime() - submittedNanos) / 1_000_000);
                        // lastResult BEFORE busy=false: shutdownBackup() waits on
                        // the busy flag and must see the fresh result.
                        lastResult = r;
                        busy.set(false);
                        emitPhase(r.status() == BackupResult.Status.SUCCESS
                                || r.status() == BackupResult.Status.NOTHING_TO_COMMIT
                                ? BackupPhase.COMPLETED : BackupPhase.FAILED);
                        emitResult(r);
                        return r;
                    });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Shutdown raced between isStarted() and submission.
            busy.set(false);
            return CompletableFuture.completedFuture(
                    BackupResult.of(BackupResult.Status.SHUTTING_DOWN));
        }
        return future;
    }

    /**
     * Runs (or waits for) one final backup during plugin shutdown.
     *
     * <p>Called by adapters from their disable hook <em>before</em>
     * {@link #close()}. Behavior:
     * <ul>
     *   <li>No-op (returns {@code null}) when {@code backup-on-shutdown} is
     *       disabled, the core isn't running, or shutdown already began.</li>
     *   <li>If a backup is already in flight, waits for it rather than
     *       starting a second one — the in-flight backup already includes
     *       commit+push, so nothing is lost.</li>
     *   <li>Blocks the caller up to {@value #SHUTDOWN_BACKUP_AWAIT_SECONDS}
     *       seconds. Adapters call this on their shutdown path where a
     *       bounded stall is acceptable; {@link #close()} still enforces its
     *       own grace window afterwards.</li>
     * </ul>
     *
     * @return the backup result, or {@code null} if skipped/timed out
     */
    public BackupResult shutdownBackup() {
        McGitConfig cfg = config;
        if (cfg == null || !cfg.backupOnShutdown || shutdown || !started) {
            return null;
        }
        if (busy.get()) {
            // A backup is already in flight (possibly still in the world-save
            // phase on another thread). Wait for it — it already includes
            // commit+push, so nothing is lost by not starting another.
            logger.info("Shutdown: waiting for in-flight backup to finish…");
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(SHUTDOWN_BACKUP_AWAIT_SECONDS);
            while (busy.get() && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            if (busy.get()) {
                logger.warn("Shutdown backup did not finish within "
                        + SHUTDOWN_BACKUP_AWAIT_SECONDS + "s — proceeding with shutdown");
                return null;
            }
            BackupResult r = lastResult;
            if (r != null) {
                logger.info("Shutdown backup " + r.status()
                        + (r.detail() != null ? " — " + r.detail() : ""));
            }
            return r;
        }
        logger.info("Shutdown: running final backup…");
        CompletableFuture<BackupResult> future = backupNow(BackupTrigger.SHUTDOWN);
        try {
            BackupResult result = future.get(SHUTDOWN_BACKUP_AWAIT_SECONDS, TimeUnit.SECONDS);
            if (result != null) {
                logger.info("Shutdown backup " + result.status()
                        + (result.detail() != null ? " — " + result.detail() : ""));
            }
            return result;
        } catch (java.util.concurrent.TimeoutException e) {
            logger.warn("Shutdown backup did not finish within "
                    + SHUTDOWN_BACKUP_AWAIT_SECONDS + "s — proceeding with shutdown");
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            logger.warn("Shutdown backup failed: " + e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Async repository status for commands; safe to call from any thread. */
    public CompletableFuture<RepoInfo> status() {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(RepoInfo.empty());
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return RepoInfo.empty();
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    return git.status(scrubber);
                } catch (Exception e) {
                    logger.warn("Status check failed: " + e.getMessage());
                    return RepoInfo.empty();
                }
            }, executor);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(RepoInfo.empty());
        }
    }

    /** Async commit history for {@code /mcgit log}; safe from any thread. */
    public CompletableFuture<java.util.List<CommitInfo>> log(int count) {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return java.util.List.<CommitInfo>of();
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    return git.recentCommits(count);
                } catch (Exception e) {
                    logger.warn("Log query failed: " + e.getMessage());
                    return java.util.List.<CommitInfo>of();
                }
            }, executor);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
    }

    /**
     * Async dry-run diff preview for {@code /mcgit diff}; safe from any thread.
     * Returns an empty list when no repo exists yet or the core isn't started.
     */
    public CompletableFuture<java.util.List<GitService.FileDiff>> diff() {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return java.util.List.<GitService.FileDiff>of();
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    return git.diffPreview(scrubber);
                } catch (Exception e) {
                    logger.warn("Diff preview failed: " + e.getMessage());
                    return java.util.List.<GitService.FileDiff>of();
                }
            }, executor);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
    }

    /**
     * Async {@code /mcgit tag <name>} — creates a lightweight tag on HEAD as
     * a named recovery point. Safe from any thread.
     */
    public CompletableFuture<GitService.TagResult> tag(String name) {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(
                    GitService.TagResult.fail("core not running"));
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return GitService.TagResult.fail("no git repository yet");
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    return git.createTag(name);
                } catch (Exception e) {
                    logger.warn("Tag failed: " + e.getMessage());
                    return GitService.TagResult.fail(
                            e.getMessage() != null ? e.getMessage() : "unknown");
                }
            }, executor);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(
                    GitService.TagResult.fail("core shutting down"));
        }
    }

    /**
     * Async {@code /mcgit restore <ref>} — extracts the tree of {@code ref}
     * into {@code backups/restore-<timestamp>/} under the server root.
     * The live worktree is never modified. Safe from any thread.
     */
    public CompletableFuture<GitService.RestoreResult> restore(String ref) {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(
                    GitService.RestoreResult.fail("core not running"));
        }
        String stamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path target = serverRoot.resolve("backups").resolve("restore-" + stamp);
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return GitService.RestoreResult.fail("no git repository yet");
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    return git.restoreTo(ref, target);
                } catch (Exception e) {
                    logger.warn("Restore failed: " + e.getMessage());
                    return GitService.RestoreResult.fail(
                            e.getMessage() != null ? e.getMessage() : "unknown");
                }
            }, executor);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(
                    GitService.RestoreResult.fail("core shutting down"));
        }
    }

    private BackupResult doBackup() {
        McGitConfig cfg = config;
        try {
            if (!cfg.hasRepoUrl()) {
                return BackupResult.of(BackupResult.Status.FAILED,
                        "repo.url is not configured in " + configFile);
            }
            String scheme = repoScheme(cfg.repoUrl);
            if (scheme == null) {
                String url = cfg.repoUrl.trim().replaceAll("\\s+", " ");
                return BackupResult.of(BackupResult.Status.FAILED,
                        "unsupported repo.url scheme — expected http(s)://, git://, ssh:// or file://: "
                                + (url.length() > 120 ? url.substring(0, 120) + "…" : url));
            }

            GitService git = gitService();
            git.open(true, cfg.branch);
            git.ensureBranch(cfg.branch);
            git.ensureIdentity(cfg.authorName, cfg.authorEmail);

            emitPhase(BackupPhase.STAGING);
            IgnoreManager.ensure(serverRoot, cfg);

            // Diff stats for listeners (Discord embed fields). Must run
            // BEFORE commitAll — afterwards the worktree is clean. A diff
            // failure must never break a backup, so failures degrade to zero.
            List<GitService.FileDiff> preview;
            try {
                preview = git.diffPreview(scrubber);
            } catch (Exception e) {
                logger.debug("Diff stats unavailable: " + e.getMessage());
                preview = List.of();
            }

            // Custom message (/mcgit commit -m) is scrubbed like file content;
            // otherwise render the configured template.
            String custom = activeCommitMessage;
            String message = custom != null && !custom.isBlank()
                    ? scrubber.scrubFreeText(custom)
                    : renderMessage(cfg.commitMessage, cfg.branch);
            GitService.CommitResult commit = git.commitAll(
                    message, cfg.authorName, cfg.authorEmail, scrubber, this::emitPhase);

            if (commit.outcome() == GitService.CommitOutcome.NOTHING_TO_COMMIT) {
                logger.debug("Backup: nothing to commit");
                activeStats = BackupStats.EMPTY;
                return BackupResult.of(BackupResult.Status.NOTHING_TO_COMMIT);
            }
            activeStats = summarize(preview);

            boolean pushed = false;
            if (cfg.autoPush) {
                String token = resolveToken(cfg);
                if (token == null) {
                    return BackupResult.of(BackupResult.Status.FAILED,
                            "no token found — set env var " + cfg.tokenEnvVar
                                    + " or create " + cfg.tokenFile + " in the server root");
                }
                emitPhase(BackupPhase.PUSHING);
                GitService.PushResult push = git.pushWithRecovery(
                        cfg.repoUrl, cfg.branch, cfg.credentialUsername, token);
                if (!push.ok()) {
                    return BackupResult.of(BackupResult.Status.PUSH_REJECTED, push.detail());
                }
                pushed = true;
            }

            return BackupResult.success(commit.commitId(), pushed);
        } catch (Exception e) {
            logger.error("Backup failed", e);
            return BackupResult.of(BackupResult.Status.FAILED, abbreviate(e));
        }
    }

    /** Aggregates per-file diff stats; -1 (too large/binary) counts as 0 lines. */
    private static BackupStats summarize(List<GitService.FileDiff> diffs) {
        int files = diffs.size();
        int ins = 0;
        int del = 0;
        for (GitService.FileDiff d : diffs) {
            if (d.addedLines() > 0) {
                ins += d.addedLines();
            }
            if (d.removedLines() > 0) {
                del += d.removedLines();
            }
        }
        return new BackupStats(files, ins, del);
    }

    private synchronized GitService gitService() {
        if (gitService == null) {
            gitService = new GitService(serverRoot, logger);
        }
        return gitService;
    }

    /**
     * Token resolution order: environment variable, then the gitignored token
     * file in the server root. The token is never logged or persisted to git.
     */
    private String resolveToken(McGitConfig cfg) {
        String env = System.getenv(cfg.tokenEnvVar);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        Path tokenFile = serverRoot.resolve(cfg.tokenFile);
        try {
            if (Files.isRegularFile(tokenFile)) {
                // First non-blank line only — tolerates trailing comments or
                // accidental extra content without leaking it into auth.
                String content = Files.readString(tokenFile).lines()
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .findFirst().orElse(null);
                if (content != null) {
                    return content;
                }
            }
        } catch (IOException e) {
            logger.warn("Could not read token file " + tokenFile + ": " + e.getMessage());
        }
        return null;
    }

    /** Returns the URL scheme if supported for git transport, else null. */
    private static String repoScheme(String url) {
        String u = url.trim().toLowerCase(java.util.Locale.ROOT);
        for (String s : new String[]{"https://", "http://", "git://", "ssh://", "file://"}) {
            if (u.startsWith(s)) {
                return s;
            }
        }
        return null;
    }

    private static String renderMessage(String template, String branch) {
        LocalDateTime now = LocalDateTime.now();
        return template
                .replace("{timestamp}", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .replace("{date}", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                .replace("{time}", now.format(DateTimeFormatter.ofPattern("HH:mm:ss")))
                .replace("{branch}", branch);
    }

    /**
     * Stops the core: no new backups, waits briefly for a running one, then
     * forces the git thread down and closes the repository.
     */
    @Override
    public void close() {
        shutdown = true;
        started = false;

        ExecutorService exec = executor;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                    logger.warn("Git thread did not finish in time — forcing shutdown");
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        GitService git = gitService;
        if (git != null) {
            git.close();
        }
        logger.info("McGit core shut down");
    }

    private static String abbreviate(Throwable t) {
        String msg = t.getMessage();
        if (msg == null) {
            msg = t.getClass().getSimpleName();
        }
        msg = msg.replaceAll("\\s+", " ").trim();
        return msg.length() > 200 ? msg.substring(0, 200) + "…" : msg;
    }
}
