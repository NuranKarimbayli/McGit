package dev.mcgit.core;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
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
    /**
     * In-flight futures submitted via {@link #submitGit}. Tracked so
     * {@link #close()} can complete exceptionally any task that
     * {@code shutdownNow()} drained without running — otherwise callers
     * (command replies) would wait on a future that never completes.
     */
    private final java.util.Set<CompletableFuture<?>> pendingGit =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile BackupResult lastResult;
    /** Wall-clock millis when {@link #lastResult} was written (heartbeat info). */
    private volatile long lastResultAtMillis;
    /** Cross-server coordination service ({@code network.enabled}); null when off. */
    private volatile CoordinationService coordination;
    /** Adapter-supplied plugin version reported to the node registry. */
    private volatile Supplier<String> versionSupplier = () -> "unknown";
    /** Non-fatal problems reported by the config loader (bad enum values). */
    private volatile List<ConfigWarning> loadWarnings = List.of();
    private final java.util.List<BackupListener> backupListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Trigger/stats of the in-flight or most recent backup (single backup at a time). */
    private volatile BackupTrigger activeTrigger = BackupTrigger.MANUAL;
    private volatile BackupStats activeStats = BackupStats.EMPTY;
    /** Custom commit message for the in-flight backup ({@code /mcgit commit -m}). */
    private volatile String activeCommitMessage;
    /** Path scope for the in-flight backup ({@code /mcgit backup <path>}). */
    private volatile List<String> activePaths;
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

    /**
     * Supplies platform environment values ({@code {hostname}},
     * {@code {worlds-count}}, {@code {platform}}) for commit-message
     * templates. Called on the git worker thread at commit time — must be
     * cheap and thread-safe. Defaults to {@link EnvSnapshot#FALLBACK}.
     */
    private volatile Supplier<EnvSnapshot> envSupplier =
            () -> EnvSnapshot.FALLBACK;

    public void setEnvSupplier(Supplier<EnvSnapshot> envSupplier) {
        if (envSupplier != null) {
            this.envSupplier = envSupplier;
        }
    }

    /**
     * Supplies the plugin version string reported to the {@code mcgit_nodes}
     * registry (Phase 1 heartbeats). Defaults to {@code "unknown"}; adapters
     * wire their descriptor version in {@code start()}.
     */
    public void setVersionSupplier(Supplier<String> versionSupplier) {
        if (versionSupplier != null) {
            this.versionSupplier = versionSupplier;
        }
    }

    /**
     * Marshals work onto the platform's backup-safe thread. Remote task
     * execution (Phase 2) must call {@link #backupNow} where the
     * {@link WorldSaver} is legal — Bukkit's main/global-region thread.
     * Defaults to inline execution, which is correct for Velocity/Bungee
     * (no worlds) and tests; the Bukkit adapter overrides with
     * {@code Sync.run}.
     */
    private volatile Consumer<Runnable> platformExecutor = Runnable::run;

    public void setPlatformExecutor(Consumer<Runnable> executor) {
        if (executor != null) {
            this.platformExecutor = executor;
        }
    }

    private EnvSnapshot envSnapshot() {
        try {
            EnvSnapshot s = envSupplier.get();
            return s != null ? s : EnvSnapshot.FALLBACK;
        } catch (Throwable t) {
            return EnvSnapshot.FALLBACK;
        }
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
        this.loadWarnings = loaded.warnings() == null
                ? List.of() : List.copyOf(loaded.warnings());
        if (loaded.localOverridesApplied()) {
            logger.info("Applied overrides from secrets.local.yml.");
        }
        try {
            McGitConfigLoader.ensureTemplate(configFile, logger);
        } catch (IOException e) {
            logger.warn("Could not extract config.template.yml: " + e.getMessage());
        }
        if (loaded.created()) {
            logger.info("Created default config at " + configFile
                    + " — set repo.url and repo.branch before the first backup.");
        }
        ensurePluginTokenFile();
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
        startCoordination();
        logger.info("McGit core started (branch=" + config.branch
                + ", secrets=" + config.secretsMode + ")");
        for (ConfigWarning w : configWarnings()) {
            logger.warn("Config warning: " + w.console());
        }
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

    /**
     * A non-fatal configuration problem surfaced at startup/reload.
     * {@code key} selects the localized message ({@code config.warn.<key>})
     * with {@code arg} as its {@code {arg}} placeholder; {@code console} is
     * the English log line.
     */
    public record ConfigWarning(String key, String arg, String console) {
    }

    /**
     * Validates the loaded config and returns every non-fatal problem —
     * missing/invalid {@code repo.url}, credentials embedded in the URL,
     * generic or invalid branch names, missing language files, RAW secrets
     * mode. Empty when the config looks sane. Called by {@link #start()}
     * (covers startup AND reload) and by adapters to warn the reload issuer.
     */
    public List<ConfigWarning> configWarnings() {
        // Loader-reported problems (invalid enum values that fell back to a
        // default) come first — they describe the file as written, before
        // the semantic checks below run on the parsed config.
        List<ConfigWarning> out = new ArrayList<>(loadWarnings);
        McGitConfig cfg = config;
        if (cfg == null) {
            return out;
        }
        if (!cfg.hasRepoUrl()) {
            out.add(new ConfigWarning("missing-url", "",
                    "repo.url is not set — backups will fail until a remote is configured"));
        } else {
            String url = cfg.repoUrl.trim();
            if (repoScheme(url) == null) {
                String shown = GitService.redactSecrets(url).replaceAll("\\s+", " ");
                out.add(new ConfigWarning("bad-scheme",
                        shown.length() > 120 ? shown.substring(0, 120) + "…" : shown,
                        "repo.url has an unsupported scheme (expected http(s)://,"
                                + " git://, ssh:// or file://): " + shown));
            } else {
                int schemeEnd = url.indexOf("://");
                if (schemeEnd > 0) {
                    String authority = url.substring(schemeEnd + 3);
                    int slash = authority.indexOf('/');
                    if (slash >= 0) {
                        authority = authority.substring(0, slash);
                    }
                    int at = authority.indexOf('@');
                    if (at > 0) {
                        out.add(new ConfigWarning("url-credentials", "",
                                "repo.url contains embedded credentials — prefer the"
                                        + " token env var or token file; the URL is stored"
                                        + " in plaintext config"));
                    }
                }
            }
        }
        String branch = cfg.branch == null ? "" : cfg.branch.trim();
        String shownBranch = branch.isEmpty() ? "servers/default" : branch;
        if (shownBranch.equals("main") || shownBranch.equals("master")
                || shownBranch.equals("default") || shownBranch.equals("servers/default")) {
            out.add(new ConfigWarning("generic-branch", shownBranch,
                    "repo.branch '" + shownBranch + "' is a shared default — set a"
                            + " per-server branch (e.g. servers/lobby) so multiple"
                            + " servers on one repo don't collide"));
        } else if (!GitService.isValidTagName(branch)) {
            out.add(new ConfigWarning("bad-branch", shownBranch,
                    "repo.branch '" + shownBranch + "' is not a valid git branch name"));
        }
        Path langDir = configFile.getParent() != null
                ? configFile.getParent().resolve("languages") : null;
        if (langDir != null && Files.isDirectory(langDir)) {
            String loc = cfg.language == null ? "" : cfg.language.trim();
            String code = LanguageManager.sanitize(loc);
            if (!LanguageManager.DEFAULT_LOCALE.equals(code)
                    && !Files.isRegularFile(langDir.resolve(code + ".yml"))) {
                out.add(new ConfigWarning("bad-language", loc,
                        "language '" + loc + "' has no matching languages/" + code
                                + ".yml — falling back to en_us"));
            }
        }
        if (cfg.secretsMode == McGitConfig.SecretsMode.RAW) {
            out.add(new ConfigWarning("raw-mode", "",
                    "secrets.mode is 'raw' — file contents are committed verbatim;"
                            + " only safe for private repositories. Scrubbing cannot"
                            + " retroactively clean secrets already in git history —"
                            + " rotate anything that was ever exposed"));
        }
        return out;
    }

    /**
     * Result of {@link #dryRun(List)} — what a backup WOULD commit, without
     * touching the index, worktree, or remote.
     */
    public record DryRunReport(boolean repoExists, String error,
                               List<GitService.FileDiff> diffs,
                               int redactedValues) {
        static DryRunReport noRepo() {
            return new DryRunReport(false, null, List.of(), 0);
        }

        static DryRunReport failed(String error) {
            return new DryRunReport(true, error, List.of(), 0);
        }

        static DryRunReport of(List<GitService.FileDiff> diffs, int redacted) {
            return new DryRunReport(true, null, diffs, redacted);
        }

        public int filesChanged() {
            return diffs.size();
        }

        public int addedLines() {
            int n = 0;
            for (GitService.FileDiff d : diffs) {
                if (d.addedLines() > 0) {
                    n += d.addedLines();
                }
            }
            return n;
        }

        public int removedLines() {
            int n = 0;
            for (GitService.FileDiff d : diffs) {
                if (d.removedLines() > 0) {
                    n += d.removedLines();
                }
            }
            return n;
        }
    }

    /**
     * Read-only preview of a backup: same status/diff/scrub pipeline as a
     * real commit but never stages, commits, saves worlds, or pushes.
     * {@code paths} follows the same scoping rules as
     * {@link #backupNow(BackupTrigger, String, List)}.
     */
    public CompletableFuture<DryRunReport> dryRun(List<String> paths) {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(DryRunReport.noRepo());
        }
        List<String> scoped = null;
        if (paths != null && !paths.isEmpty()) {
            paths = expandSpacedPaths(paths);
            String error = validateBackupPaths(paths);
            if (error != null) {
                return CompletableFuture.completedFuture(DryRunReport.failed(error));
            }
            scoped = paths.stream()
                    .map(p -> p.trim().replace('\\', '/'))
                    .map(p -> p.replaceAll("/+$", ""))
                    .toList();
        }
        final List<String> scope = scoped;
        try {
            return submitGit(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return DryRunReport.noRepo();
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    // Same ignore management a real backup performs, so the
                    // preview reflects exactly what would be committed.
                    McGitConfig cfg = config;
                    if (cfg != null) {
                        IgnoreManager.ensure(serverRoot, cfg);
                    }
                    int before = scrubber != null ? scrubber.redactionCount() : 0;
                    List<GitService.FileDiff> diffs =
                            git.diffPreview(scrubber, scope);
                    int redacted = scrubber != null
                            ? scrubber.redactionCount() - before : 0;
                    return DryRunReport.of(diffs, redacted);
                } catch (Exception e) {
                    logger.warn("Dry run failed: " + e.getMessage());
                    return DryRunReport.failed(
                            e.getMessage() != null ? e.getMessage() : "unknown");
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(
                    DryRunReport.failed("core shutting down"));
        }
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
        return backupNow(trigger, commitMessage, null);
    }

    /**
     * As {@link #backupNow(BackupTrigger, String)} but commits only
     * {@code paths} — validated relative paths (files or directories) under
     * the server root, e.g. {@code plugins/Essentials}. {@code null}/empty
     * backs up the whole tree. Invalid paths fail fast with
     * {@link BackupResult.Status#FAILED} before any git work.
     */
    public CompletableFuture<BackupResult> backupNow(BackupTrigger trigger,
                                                     String commitMessage,
                                                     List<String> paths) {
        if (!isStarted()) {
            return CompletableFuture.completedFuture(BackupResult.of(BackupResult.Status.SHUTTING_DOWN));
        }
        List<String> scoped = null;
        if (paths != null && !paths.isEmpty()) {
            paths = expandSpacedPaths(paths);
            String error = validateBackupPaths(paths);
            if (error != null) {
                return CompletableFuture.completedFuture(
                        BackupResult.of(BackupResult.Status.FAILED, error));
            }
            scoped = paths.stream()
                    .map(p -> p.trim().replace('\\', '/'))
                    .map(p -> p.replaceAll("/+$", ""))
                    .toList();
        }
        // Pre-flight config check BEFORE the busy flag, world save, and any
        // BackupPhase emission — a missing/invalid repo.url must fail cleanly
        // without starting a misleading progress UI (BossBar) or saving worlds
        // for a backup that can never run.
        String configError = backupConfigError();
        if (configError != null) {
            return CompletableFuture.completedFuture(
                    BackupResult.of(BackupResult.Status.FAILED, configError));
        }
        if (!busy.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(BackupResult.of(BackupResult.Status.ALREADY_RUNNING));
        }
        // Set only after winning the busy flag — an in-flight backup must
        // never pick up a message meant for a rejected concurrent run.
        activeCommitMessage = commitMessage;
        activePaths = scoped;
        activeTrigger = trigger != null ? trigger : BackupTrigger.MANUAL;
        activeStats = BackupStats.EMPTY;
        submittedNanos = System.nanoTime();
        try {
            if (worldSaver != null) {
                emitPhase(BackupPhase.SAVING_WORLDS);
                worldSaver.saveAll();
            }
        } catch (Throwable t) {
            // Same terminal contract as the async path: lastResult before
            // busy=false, then FAILED phase + result — otherwise listeners
            // (BossBar, Discord) hang on the SAVING_WORLDS phase forever.
            BackupResult r = BackupResult.of(BackupResult.Status.FAILED,
                            "world save failed: "
                                    + GitService.redactSecrets(abbreviate(t)))
                    .withMeta(activeTrigger, activeStats,
                            (System.nanoTime() - submittedNanos) / 1_000_000);
            lastResult = r;
            lastResultAtMillis = System.currentTimeMillis();
            busy.set(false);
            logger.error("World save failed — backup aborted", t);
            emitPhase(BackupPhase.FAILED);
            emitResult(r);
            return CompletableFuture.completedFuture(r);
        }
        CompletableFuture<BackupResult> future;
        try {
            future = submitGit(this::doBackup)
                    .handle((result, error) -> {
                        BackupResult base = error != null
                                ? BackupResult.of(BackupResult.Status.FAILED, String.valueOf(error))
                                : result;
                        BackupResult r = base.withMeta(activeTrigger, activeStats,
                                (System.nanoTime() - submittedNanos) / 1_000_000);
                        // lastResult BEFORE busy=false: shutdownBackup() waits on
                        // the busy flag and must see the fresh result.
                        lastResult = r;
                        lastResultAtMillis = System.currentTimeMillis();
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

    /**
     * Like {@code CompletableFuture.supplyAsync(task, executor)} but tracks
     * the returned future in {@link #pendingGit} so {@link #close()} can
     * complete it exceptionally when {@code shutdownNow()} drains the queue
     * without running it. Re-throws {@code RejectedExecutionException} so
     * callers' existing fallback handling keeps working.
     */
    private <T> CompletableFuture<T> submitGit(java.util.function.Supplier<T> task) {
        CompletableFuture<T> f = new CompletableFuture<>();
        pendingGit.add(f);
        try {
            executor.execute(() -> {
                try {
                    f.complete(task.get());
                } catch (Throwable t) {
                    f.completeExceptionally(t);
                } finally {
                    pendingGit.remove(f);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            pendingGit.remove(f);
            throw e;
        }
        return f;
    }

    /** Async repository status for commands; safe to call from any thread. */
    public CompletableFuture<RepoInfo> status() {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(RepoInfo.empty());
        }
        try {
            return submitGit(() -> {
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
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(RepoInfo.empty());
        }
    }

    /** Async ignored-path listing for {@code /mcgit ignores}; any thread. */
    public CompletableFuture<IgnoreReport> ignores(String filter) {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(IgnoreReport.empty());
        }
        try {
            return submitGit(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return IgnoreReport.empty();
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    return git.ignoredPaths(filter);
                } catch (Exception e) {
                    logger.warn("Ignores scan failed: " + e.getMessage());
                    return IgnoreReport.empty();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(IgnoreReport.empty());
        }
    }

    /** Async commit history for {@code /mcgit log}; safe from any thread. */
    public CompletableFuture<java.util.List<CommitInfo>> log(int count) {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
        try {
            return submitGit(() -> {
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
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
    }

    /**
     * Async {@code /mcgit doctor} audit: {@code .git} size, oversized
     * worktree files, and unpushed-commit count. Safe from any thread;
     * returns {@link DoctorReport#noRepo()} before the first backup.
     */
    public CompletableFuture<DoctorReport> doctor() {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(DoctorReport.noRepo());
        }
        try {
            return submitGit(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return DoctorReport.noRepo();
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    McGitConfig cfg = config;
                    String branch = cfg != null ? cfg.branch : null;
                    return new DoctorReport(true, git.gitDirSize(),
                            git.largeFiles(50L * 1024 * 1024, 20),
                            git.unpushedCount(branch),
                            git.remoteConfigured(), branch);
                } catch (Exception e) {
                    logger.warn("Doctor audit failed: " + e.getMessage());
                    return DoctorReport.noRepo();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(DoctorReport.noRepo());
        }
    }

    /**
     * Async {@code /mcgit dashboard}: aggregates the tip commit of every
     * configured node branch plus the local server. Attempts one best-effort
     * fetch first so remote tips are fresh; falls back to local refs on
     * failure. Safe to call from any thread.
     */
    public CompletableFuture<java.util.List<DashboardNode>> dashboard() {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
        try {
            return submitGit(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return java.util.List.<DashboardNode>of();
                    }
                    GitService git = gitService();
                    git.open(false, null);

                    McGitConfig cfg = config;
                    String localBranch = cfg != null ? cfg.branch : null;
                    // Fetch only the branches the dashboard will display —
                    // avoids pulling every branch of a large shared repo.
                    java.util.List<String> wanted = new java.util.ArrayList<>();
                    if (localBranch != null) {
                        wanted.add(localBranch);
                    }
                    if (cfg != null) {
                        for (McGitConfig.DashboardNodeSpec spec : cfg.dashboardNodes) {
                            if (!wanted.contains(spec.branch())) {
                                wanted.add(spec.branch());
                            }
                        }
                    }
                    // Private repos reject anonymous fetches — reuse the
                    // push credentials when a token is configured, otherwise
                    // dashboard tips stay stale forever.
                    if (!wanted.isEmpty()) {
                        String token = cfg != null ? resolveToken(cfg) : null;
                        org.eclipse.jgit.transport.CredentialsProvider creds =
                                token != null
                                        ? new org.eclipse.jgit.transport
                                                .UsernamePasswordCredentialsProvider(
                                                cfg.credentialUsername, token)
                                        : null;
                        git.fetchRemote(wanted, creds);
                    }

                    java.util.List<DashboardNode> nodes = new java.util.ArrayList<>();
                    if (localBranch != null) {
                        nodes.add(tipNode(localBranch, localBranch,
                                localBranch, true, git));
                    }
                    if (cfg != null) {
                        for (McGitConfig.DashboardNodeSpec spec : cfg.dashboardNodes) {
                            if (spec.branch().equals(localBranch)) {
                                continue; // local node already listed first
                            }
                            nodes.add(tipNode(spec.name(), spec.name(),
                                    spec.branch(), false, git));
                        }
                    }
                    return nodes;
                } catch (Exception e) {
                    logger.warn("Dashboard query failed: " + e.getMessage());
                    return java.util.List.<DashboardNode>of();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
    }

    private static DashboardNode tipNode(String name, String displayName,
                                         String branch, boolean local,
                                         GitService git) {
        try {
            return new DashboardNode(name, branch, local, git.branchTip(branch));
        } catch (Exception e) {
            return DashboardNode.empty(displayName, branch, local);
        }
    }

    // --------------------- network coordination (Phase 1) ---------------------

    /**
     * Starts the {@code mcgit-coord} heartbeat service when
     * {@code network.enabled} is set. Connection failures never reach
     * {@link #start()} — the service retries with backoff in the background
     * and {@code /mcgit network} reports unreachable until it recovers.
     */
    private void startCoordination() {
        McGitConfig cfg = config;
        if (cfg == null || !cfg.networkEnabled) {
            return;
        }
        String nodeName = resolveNodeName(cfg);
        CoordinationService svc = new CoordinationService(
                cfg.networkJdbcUrl, cfg.networkUsername, cfg.networkPassword,
                nodeName, cfg.branch,
                cfg.networkHeartbeatSeconds, cfg.networkStaleSeconds,
                cfg.networkTaskTtlSeconds,
                logger,
                () -> {
                    EnvSnapshot s = envSnapshot();
                    return s != null ? s.platform() : null;
                },
                versionSupplier::get,
                this::lastBackupInfo);
        svc.setTaskRunner(this::executeClaimedTask);
        this.coordination = svc;
        svc.start();
        logger.info("Network coordination enabled — node '" + nodeName
                + "' heartbeats every " + cfg.networkHeartbeatSeconds + "s"
                + " (stale after " + cfg.networkStaleSeconds + "s)");
    }

    /** Registry identity: {@code network.node-name}, else last branch segment. */
    private String resolveNodeName(McGitConfig cfg) {
        String n = cfg.networkNodeName != null ? cfg.networkNodeName.trim() : "";
        if (n.isEmpty()) {
            String b = cfg.branch == null ? "" : cfg.branch.trim();
            n = b.substring(b.lastIndexOf('/') + 1);
        }
        // Column is VARCHAR(64); keep [A-Za-z0-9_-] so names are safe in
        // every report and future task routing.
        StringBuilder sb = new StringBuilder(Math.min(n.length(), 64));
        for (int i = 0; i < n.length() && sb.length() < 64; i++) {
            char c = n.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            sb.append(ok ? c : '-');
        }
        String out = sb.toString();
        return out.isBlank() || out.chars().allMatch(c -> c == '-')
                ? "unknown" : out;
    }

    /** This server's registry name (same derivation the heartbeat uses). */
    private String localNodeName() {
        McGitConfig cfg = config;
        return cfg != null ? resolveNodeName(cfg) : null;
    }

    /** Last backup outcome for heartbeat upserts; null before the first run. */
    private CoordinationService.NodeBackupInfo lastBackupInfo() {
        BackupResult r = lastResult;
        if (r == null || r.status() == null) {
            return null;
        }
        Long epoch = lastResultAtMillis > 0
                ? lastResultAtMillis / 1000 : null;
        return new CoordinationService.NodeBackupInfo(r.status().name(), epoch);
    }

    /**
     * Async {@code /mcgit network}: live node registry from the shared
     * database. Runs on the {@code mcgit-coord} thread — never the git
     * thread — so a slow DB can't delay backups. Disabled coordination or
     * an unreachable database yield a report, never an exception.
     */
    public CompletableFuture<NetworkReport> network() {
        McGitConfig cfg = config;
        CoordinationService svc = coordination;
        if (cfg == null || !cfg.networkEnabled || svc == null) {
            return CompletableFuture.completedFuture(NetworkReport.disabled());
        }
        return svc.queryNodes(localNodeName());
    }

    /** Whether the coordination layer is configured on ({@code network.enabled}). */
    public boolean networkEnabled() {
        McGitConfig cfg = config;
        return cfg != null && cfg.networkEnabled;
    }

    /**
     * Enqueues remote {@code BACKUP} tasks (Phase 2):
     * {@code /mcgit backup --node <name>} or {@code --all} ({@code "*"}).
     * {@code paths} is the same space-joined path argument local backups
     * take; the <em>target</em> node re-validates it before running.
     * Disabled coordination or an unreachable database yield a report,
     * never an exception.
     */
    public CompletableFuture<NetworkDispatchReport> networkBackup(
            String remote, String paths, String createdBy) {
        McGitConfig cfg = config;
        CoordinationService svc = coordination;
        if (cfg == null || !cfg.networkEnabled || svc == null) {
            return CompletableFuture.completedFuture(
                    NetworkDispatchReport.disabled());
        }
        String target;
        if (CommandRouter.REMOTE_ALL.equals(remote)) {
            target = CommandRouter.REMOTE_ALL;
        } else {
            target = sanitizeNodeName(remote);
            if (target == null) {
                return CompletableFuture.completedFuture(
                        NetworkDispatchReport.of(localNodeName(),
                                List.of(new NetworkDispatchReport.Entry(
                                        String.valueOf(remote), false,
                                        "invalid node name"))));
            }
        }
        return svc.dispatchBackup(target, paths, null, createdBy,
                localNodeName());
    }

    /**
     * Runs a claimed remote task. Invoked on the {@code mcgit-coord}
     * thread; the actual {@link #backupNow} call is marshalled through
     * {@link #platformExecutor} so the world-save phase lands on the
     * platform's backup-safe thread. Busy/shutdown outcomes requeue the
     * task instead of failing it — a remote backup is idempotent and the
     * queue TTL still bounds retries.
     */
    private void executeClaimedTask(CoordinationService.NetworkTask task,
                                    CoordinationService.TaskCompletion done) {
        if (!isStarted()) {
            done.finish(false, "SHUTTING_DOWN", "core stopped");
            return;
        }
        List<String> paths = task.paths() == null || task.paths().isBlank()
                ? null : List.of(task.paths());
        try {
            platformExecutor.accept(() -> {
                if (!isStarted()) {
                    done.finish(false, "SHUTTING_DOWN", "core stopped");
                    return;
                }
                backupNow(BackupTrigger.REMOTE, task.message(), paths)
                        .thenAccept(r -> {
                            switch (r.status()) {
                                case SUCCESS, NOTHING_TO_COMMIT -> done.finish(
                                        true, r.status().name(), r.detail());
                                case ALREADY_RUNNING, SHUTTING_DOWN ->
                                        done.requeue();
                                default -> done.finish(false,
                                        r.status().name(), r.detail());
                            }
                        })
                        .exceptionally(err -> {
                            done.finish(false, "FAILED",
                                    String.valueOf(err));
                            return null;
                        });
            });
        } catch (RuntimeException e) {
            done.finish(false, "FAILED", String.valueOf(e));
        }
    }

    /**
     * Sanitizes a user-supplied node name to the registry alphabet
     * ({@code [A-Za-z0-9_-]}, max 64) — same rules
     * {@link #resolveNodeName} applies to self-registration. Returns
     * {@code null} when nothing usable remains.
     */
    private static String sanitizeNodeName(String raw) {
        if (raw == null) {
            return null;
        }
        String n = raw.trim();
        if (n.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(Math.min(n.length(), 64));
        for (int i = 0; i < n.length() && sb.length() < 64; i++) {
            char c = n.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            sb.append(ok ? c : '-');
        }
        String out = sb.toString();
        return out.isBlank() || out.chars().allMatch(c -> c == '-')
                ? null : out;
    }

    /**
     * Async worktree change signature for debounced auto-backup polling.
     * {@code null} = clean (or no repo / core not running); otherwise a stable
     * string of sorted changed paths. Safe to call from any thread.
     */
    public CompletableFuture<String> changeSignature() {
        if (!started || executor == null || executor.isShutdown()) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            return submitGit(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return null;
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    return git.changeSignature(scrubber);
                } catch (Exception e) {
                    logger.debug("Change signature check failed: " + e.getMessage());
                    return null;
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(null);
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
            return submitGit(() -> {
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
            });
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
            return submitGit(() -> {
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
            });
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
        try {
            return submitGit(() -> {
                try {
                    if (!Files.isDirectory(serverRoot.resolve(".git"))) {
                        return GitService.RestoreResult.fail("no git repository yet");
                    }
                    // Stamp + uniqueness check run on the git thread: the
                    // single-threaded executor serializes restores, so two
                    // concurrent /mcgit restore calls can't pick the same
                    // second-resolution directory name (the old caller-side
                    // check raced exactly that way).
                    String stamp = java.time.LocalDateTime.now()
                            .format(java.time.format.DateTimeFormatter
                                    .ofPattern("yyyyMMdd-HHmmss"));
                    Path stampTarget = serverRoot.resolve("backups")
                            .resolve("restore-" + stamp);
                    for (int i = 1; Files.exists(stampTarget); i++) {
                        stampTarget = serverRoot.resolve("backups")
                                .resolve("restore-" + stamp + "-" + i);
                    }
                    GitService git = gitService();
                    git.open(false, null);
                    GitService.RestoreResult r = git.restoreTo(ref, stampTarget);
                    if (r.ok()) {
                        pruneRestoreDirs();
                    }
                    return r;
                } catch (Exception e) {
                    logger.warn("Restore failed: " + e.getMessage());
                    return GitService.RestoreResult.fail(
                            e.getMessage() != null ? e.getMessage() : "unknown");
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(
                    GitService.RestoreResult.fail("core shutting down"));
        }
    }

    /**
     * {@code /mcgit backup a b} arrives as one space-joined arg. When no
     * single path literally named {@code "a b"} exists, treat the tokens as
     * separate paths so multi-path scoping works; a real directory whose
     * name contains spaces still wins because the joined path exists.
     */
    private List<String> expandSpacedPaths(List<String> paths) {
        if (paths.size() != 1) {
            return paths;
        }
        String p = paths.get(0);
        if (p == null || p.indexOf(' ') < 0) {
            return paths;
        }
        Path root = serverRoot.toAbsolutePath().normalize();
        Path cand = root.resolve(p.trim()).normalize();
        if (cand.startsWith(root) && Files.exists(cand)) {
            return paths;
        }
        List<String> parts = new ArrayList<>();
        for (String t : p.trim().split("\\s+")) {
            if (!t.isEmpty()) {
                parts.add(t);
            }
        }
        return parts.size() > 1 ? parts : paths;
    }

    /** Matches {@code restore-<yyyyMMdd>-<HHmmss>[-n]} dir names only. */
    private static final java.util.regex.Pattern RESTORE_DIR =
            java.util.regex.Pattern.compile("restore-\\d{8}-\\d{6}(-\\d+)?");

    /**
     * Deletes oldest {@code backups/restore-*} dirs beyond
     * {@code restore.max-dirs} so restore output can't grow unboundedly.
     * Ordered by last-modified time, NOT name: a pruned timestamp can be
     * reused by a later restore (the name only needs to be unique at
     * creation), which would make lexical order lie about age.
     * Runs on the git thread right after a successful restore.
     */
    private void pruneRestoreDirs() {
        McGitConfig cfg = config;
        int keep = cfg != null ? cfg.restoreMaxDirs : 10;
        if (keep <= 0) {
            return;
        }
        Path backups = serverRoot.resolve("backups");
        if (!Files.isDirectory(backups)) {
            return;
        }
        record AgedDir(Path path, java.nio.file.attribute.FileTime mtime) { }
        List<AgedDir> dirs = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(backups)) {
            for (Path p : (Iterable<Path>) stream.filter(x -> Files.isDirectory(x)
                    && RESTORE_DIR.matcher(x.getFileName().toString()).matches())::iterator) {
                try {
                    dirs.add(new AgedDir(p, Files.getLastModifiedTime(p)));
                } catch (IOException e) {
                    logger.debug("Restore prune stat failed: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            logger.debug("Restore prune scan failed: " + e.getMessage());
            return;
        }
        if (dirs.size() <= keep) {
            return;
        }
        // Oldest first; name as tie-break keeps ordering deterministic when
        // two restores land in the same mtime tick.
        dirs.sort(Comparator.comparing(AgedDir::mtime)
                .thenComparing(d -> d.path().getFileName().toString()));
        int deleted = 0;
        for (int i = 0; i < dirs.size() - keep; i++) {
            try {
                deleteRecursively(dirs.get(i).path());
                deleted++;
            } catch (IOException e) {
                logger.warn("Could not prune " + dirs.get(i).path().getFileName()
                        + ": " + e.getMessage());
            }
        }
        if (deleted > 0) {
            logger.info("Pruned " + deleted + " old restore dir(s)"
                    + " (restore.max-dirs=" + keep + ")");
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * Validates user-supplied backup paths for {@code /mcgit backup <path>}.
     * Returns an error description, or {@code null} when every path is a
     * safe relative file/dir under the server root.
     */
    private String validateBackupPaths(List<String> paths) {
        Path root = serverRoot.toAbsolutePath().normalize();
        for (String raw : paths) {
            if (raw == null || raw.isBlank()) {
                return "empty backup path";
            }
            String p = raw.trim().replace('\\', '/');
            while (p.startsWith("/")) {
                p = p.substring(1);
            }
            if (p.isEmpty() || p.equals(".") || p.startsWith("~")) {
                return "invalid backup path '" + raw + "'";
            }
            // Reject traversal, "." segments, .git at ANY depth, and git
            // pathspec magic chars (* ? [ :) — JGit treats them as wildcards
            // or pathspec syntax, which could stage unintended paths.
            for (String seg : p.split("/")) {
                if (seg.equals("..") || seg.equals(".") || seg.isEmpty()) {
                    return "invalid backup path '" + raw + "'";
                }
                if (seg.equalsIgnoreCase(".git")) {
                    return "cannot back up '.git'";
                }
            }
            if (p.indexOf('*') >= 0 || p.indexOf('?') >= 0
                    || p.indexOf('[') >= 0 || p.indexOf(':') >= 0) {
                return "invalid backup path '" + raw + "'";
            }
            Path resolved = root.resolve(p).normalize();
            if (!resolved.startsWith(root)) {
                return "path escapes the server root: '" + raw + "'";
            }
            if (!Files.exists(resolved)) {
                return "path does not exist: '" + raw + "'";
            }
        }
        return null;
    }

    /**
     * Filesystem tab-completion for {@code /mcgit backup <path>}: lists
     * entries under {@code prefix}'s parent dir matching its last segment.
     * Returns relative posix paths; directories get a trailing {@code /}.
     * Synchronous and cheap (one directory listing) — safe on command threads.
     */
    public List<String> suggestPaths(String prefix) {
        Path root = serverRoot.toAbsolutePath().normalize();
        String p = prefix == null ? "" : prefix.trim().replace('\\', '/');
        int slash = p.lastIndexOf('/');
        Path base = slash >= 0 ? root.resolve(p.substring(0, slash)) : root;
        String match = (slash >= 0 ? p.substring(slash + 1) : p)
                .toLowerCase(java.util.Locale.ROOT);
        base = base.normalize();
        if (!base.startsWith(root) || !Files.isDirectory(base)) {
            return List.of();
        }
        String dirPrefix = slash >= 0 ? p.substring(0, slash + 1) : "";
        try (java.util.stream.Stream<Path> stream = Files.list(base)) {
            return stream
                    .filter(path -> !path.getFileName().toString()
                            .equalsIgnoreCase(".git"))
                    .map(path -> {
                        String name = path.getFileName().toString();
                        return dirPrefix + name + (Files.isDirectory(path) ? "/" : "");
                    })
                    .filter(name -> name.toLowerCase(java.util.Locale.ROOT)
                            .startsWith(dirPrefix + match))
                    .sorted(java.util.Comparator
                            .<String>comparingInt(s -> s.endsWith("/") ? 1 : 0)
                            .thenComparing(String::compareToIgnoreCase))
                    .limit(50)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private BackupResult doBackup() {
        McGitConfig cfg = config;
        try {
            // Normally unreachable — backupNow() pre-validates — but kept as
            // a safety net if doBackup is ever invoked another way.
            String configError = backupConfigError();
            if (configError != null) {
                return BackupResult.of(BackupResult.Status.FAILED, configError);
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
                preview = git.diffPreview(scrubber, activePaths);
            } catch (Exception e) {
                logger.debug("Diff stats unavailable: " + e.getMessage());
                preview = List.of();
            }

            // Custom message (/mcgit commit -m) is scrubbed like file content;
            // otherwise render the configured template.
            String custom = activeCommitMessage;
            String message = custom != null && !custom.isBlank()
                    ? scrubber.scrubFreeText(custom)
                    : CommitTemplate.render(cfg.commitMessage, cfg.branch,
                            envSnapshot());
            GitService.CommitResult commit = git.commitAll(
                    message, cfg.authorName, cfg.authorEmail, scrubber, this::emitPhase,
                    activePaths);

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
                                    + " or create " + cfg.tokenFile + " in "
                                    + pluginDataDir() + " (or the server root)");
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
            return BackupResult.of(BackupResult.Status.FAILED,
                    GitService.redactSecrets(abbreviate(e)));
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
     * The plugin data directory — parent of {@code mcgit.yml}
     * ({@code plugins/McGit} on Bukkit/Bungee, {@code plugins/mcgit} on
     * Velocity). {@code null}-safe: falls back to the server root.
     */
    private Path pluginDataDir() {
        Path parent = configFile.getParent();
        return parent != null ? parent : serverRoot;
    }

    /**
     * The token file inside the plugin data dir, or {@code null} when
     * {@code token.file} would escape it (absolute path, {@code ..}).
     */
    private Path pluginTokenFile(McGitConfig cfg) {
        Path dir = pluginDataDir();
        Path f = dir.resolve(cfg.tokenFile).normalize();
        return f.startsWith(dir) ? f : null;
    }

    /**
     * Creates an empty token file in the plugin data dir on first run so
     * operators have an obvious place to paste their token. Never
     * overwrites an existing file; POSIX permissions are restricted to
     * owner-only where the filesystem supports it (no-op on Windows).
     * Runs on every {@link #start()} — startup AND reload.
     */
    private void ensurePluginTokenFile() {
        McGitConfig cfg = config;
        if (cfg == null) {
            return;
        }
        Path f = pluginTokenFile(cfg);
        if (f == null) {
            return;
        }
        try {
            if (Files.notExists(f)) {
                if (f.getParent() != null) {
                    Files.createDirectories(f.getParent());
                }
                Files.createFile(f);
                try {
                    Files.setPosixFilePermissions(f,
                            java.nio.file.attribute.PosixFilePermissions
                                    .fromString("rw-------"));
                } catch (UnsupportedOperationException
                         | java.nio.file.NoSuchFileException ignored) {
                    // Non-POSIX filesystem (Windows) — best effort only.
                }
                logger.info("Created empty token file " + f
                        + " — paste your GitHub token there, or set env var "
                        + cfg.tokenEnvVar + ".");
            }
        } catch (IOException e) {
            logger.warn("Could not create token file " + f + ": " + e.getMessage());
        }
    }

    /**
     * Token resolution order: environment variable, then the token file in
     * the plugin data dir, then the legacy token file in the server root
     * (keeps pre-existing setups working). Empty/whitespace files are
     * skipped. The token is never logged or persisted to git.
     */
    String resolveToken(McGitConfig cfg) {
        String env = System.getenv(cfg.tokenEnvVar);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        Path pluginFile = pluginTokenFile(cfg);
        String fromPlugin = pluginFile != null ? readTokenFile(pluginFile) : null;
        if (fromPlugin != null) {
            return fromPlugin;
        }
        // Legacy server-root fallback — normalized + contained so a
        // misconfigured token.file ("../x", absolute path) can't make us
        // read an arbitrary file off disk and send it as a credential.
        Path root = serverRoot.toAbsolutePath().normalize();
        Path rootFile = root.resolve(cfg.tokenFile).normalize();
        return rootFile.startsWith(root) ? readTokenFile(rootFile) : null;
    }

    /**
     * First non-blank line of {@code file}, or {@code null} when missing,
     * unreadable, or empty. Tolerates trailing comments or accidental
     * extra content without leaking it into auth.
     */
    private String readTokenFile(Path file) {
        try {
            if (Files.isRegularFile(file)) {
                return Files.readString(file).lines()
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .findFirst().orElse(null);
            }
        } catch (IOException e) {
            logger.warn("Could not read token file " + file + ": " + e.getMessage());
        }
        return null;
    }

    /**
     * Pre-flight validation of {@code repo.url}: returns a human-readable
     * failure detail, or {@code null} when the config can run a backup.
     * Called by {@link #backupNow} before any phase/world-save work so a
     * misconfigured repo fails instantly instead of showing progress UI.
     */
    private String backupConfigError() {
        McGitConfig cfg = config;
        if (cfg == null || !cfg.hasRepoUrl()) {
            return "repo.url is not configured in " + configFile;
        }
        if (repoScheme(cfg.repoUrl) == null) {
            String url = GitService.redactSecrets(
                    cfg.repoUrl.trim().replaceAll("\\s+", " "));
            return "unsupported repo.url scheme — expected http(s)://, git://, ssh:// or file://: "
                    + (url.length() > 120 ? url.substring(0, 120) + "…" : url);
        }
        // An invalid branch name fails deep inside JGit with cryptic errors
        // (or worse, produces a malformed push refspec) — reject it up front.
        String branch = cfg.branch == null ? "" : cfg.branch.trim();
        if (branch.isEmpty()) {
            return "repo.branch is empty in " + configFile;
        }
        if (!GitService.isValidTagName(branch)) {
            String shown = branch.length() > 60 ? branch.substring(0, 60) + "…" : branch;
            return "repo.branch '" + shown + "' is not a valid git branch name — fix it in "
                    + configFile;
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

    /**
     * Stops the core: no new backups, waits briefly for a running one, then
     * forces the git thread down and closes the repository.
     */
    @Override
    public void close() {
        shutdown = true;
        started = false;

        CoordinationService cs = coordination;
        coordination = null;
        if (cs != null) {
            cs.close();
        }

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

        // Tasks still queued when shutdownNow() drained the executor never
        // ran — complete their futures so callers don't wait forever.
        for (CompletableFuture<?> f : pendingGit) {
            f.completeExceptionally(new java.util.concurrent.CancellationException(
                    "McGit core shut down"));
        }
        pendingGit.clear();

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
