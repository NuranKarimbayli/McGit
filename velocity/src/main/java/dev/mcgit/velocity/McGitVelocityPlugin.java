package dev.mcgit.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import dev.mcgit.core.BackupResult;
import dev.mcgit.core.BackupTrigger;
import dev.mcgit.core.ConsoleText;
import dev.mcgit.core.DebouncedBackup;
import dev.mcgit.core.DiscordNotifier;
import dev.mcgit.core.EnvSnapshot;
import dev.mcgit.core.LanguageFiles;
import dev.mcgit.core.LanguageManager;
import dev.mcgit.core.McGitConfig;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPaths;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.Messages;
import dev.mcgit.core.UpdateChecker;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Velocity proxy adapter for McGit. Velocity proxies own no worlds, so no
 * {@link dev.mcgit.core.WorldSaver} is registered — the git phase runs fully
 * async on the core's dedicated thread.
 *
 * <p>Velocity has no main thread; {@link com.velocitypowered.api.command.CommandSource}
 * is safe to message from any thread, which the command relies on.
 */
@Plugin(
        id = "mcgit",
        name = "McGit",
        version = "1.0.0",
        description = "Git-backed backup of proxy configuration",
        authors = {"Nuran"}
)
public final class McGitVelocityPlugin {

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;

    private volatile McGitCore core;
    private Path serverRoot;
    private ScheduledTask autoBackupTask;
    private DebouncedBackup debouncer;
    private DiscordNotifier discord;
    private UpdateChecker updates;
    private ScheduledTask updateTask;
    private volatile Messages messages = Messages.empty();
    private volatile String activeLocale = LanguageManager.DEFAULT_LOCALE;
    private McGitVelocityCommand command;
    private final java.util.List<String> registeredAliases = new java.util.ArrayList<>();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean();
    /** Set by {@link #onProxyShutdown} — a queued reload rebuild must not resurrect the core. */
    private volatile boolean disabled;

    @Inject
    public McGitVelocityPlugin(ProxyServer proxy, Logger logger,
                               @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        // plugins/mcgit -> plugins -> proxy root
        serverRoot = McGitPaths.serverRoot(dataDirectory);
        Path configFile = dataDirectory.resolve("mcgit.yml");

        core = new McGitCore(serverRoot, configFile, new VelocityLogger(logger));
        core.setEnvSupplier(() -> new EnvSnapshot(
                EnvSnapshot.localHostname(), null, "velocity"));
        core.setVersionSupplier(this::version);
        core.setPlatformExecutor(r -> proxy.getScheduler()
                .buildTask(this, r::run).schedule());
        try {
            core.start();
        } catch (IOException e) {
            logger.error("McGit failed to start: {}", e.getMessage(), e);
            return;
        }

        command = new McGitVelocityCommand(this);
        proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("mcgit").plugin(this).build(),
                command);
        syncAliases();

        scheduleAutoBackup();
        startDiscord();
        startUpdateChecker();
        reloadMessages();

        logger.info("McGit enabled — proxy root: {}, branch: {}", serverRoot, core.config().branch);
    }

    /**
     * Registers the repeating backup task on Velocity's scheduler.
     * No WorldSaver exists on a proxy, so backupNow() is safe off-thread.
     */
    private void scheduleAutoBackup() {
        if (autoBackupTask != null) {
            autoBackupTask.cancel();
            autoBackupTask = null;
        }
        debouncer = null;
        McGitConfig cfg = core.config();
        int minutes = cfg.autoBackupIntervalMinutes;
        if (minutes <= 0) {
            return;
        }
        if (cfg.autoBackupMode == McGitConfig.AutoBackupMode.INTERVAL) {
            Duration interval = Duration.ofMinutes(minutes);
            autoBackupTask = proxy.getScheduler()
                    .buildTask(this, this::runScheduledBackup)
                    .delay(interval).repeat(interval).schedule();
            logger.info("Auto-backup scheduled every {} minute(s)", minutes);
            return;
        }
        debouncer = new DebouncedBackup(cfg.debounceSettleMinutes, minutes);
        Duration interval = Duration.ofMinutes(cfg.debounceCheckMinutes);
        autoBackupTask = proxy.getScheduler()
                .buildTask(this, this::runDebouncedCheck)
                .delay(interval).repeat(interval).schedule();
        logger.info("Debounced auto-backup: check every {} min, settle {} min, max-wait {} min",
                cfg.debounceCheckMinutes, cfg.debounceSettleMinutes, minutes);
    }

    /**
     * One debounced poll; {@link DebouncedBackup#tick} runs on the git
     * thread (changeSignature's completion thread) — backupNow() is safe
     * off-main on a proxy (no WorldSaver).
     */
    private void runDebouncedCheck() {
        McGitCore c = core;
        DebouncedBackup d = debouncer;
        if (c == null || d == null) {
            return;
        }
        c.changeSignature().thenAccept(sig -> {
            // Guard against a stale debouncer across /mcgit reload.
            if (debouncer == d && d.tick(sig != null, sig, System.nanoTime())) {
                runScheduledBackup();
            }
        });
    }

    private void runScheduledBackup() {
        McGitCore c = core;
        if (c == null) {
            return;
        }
        c.backupNow(BackupTrigger.AUTO).thenAccept(result -> {
            if (result.status() != BackupResult.Status.SUCCESS
                    && result.status() != BackupResult.Status.NOTHING_TO_COMMIT) {
                logger.warn("Scheduled backup {}{}", result.status(),
                        result.detail() != null ? " — " + result.detail() : "");
            }
        });
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        disabled = true;
        if (autoBackupTask != null) {
            autoBackupTask.cancel();
            autoBackupTask = null;
        }
        if (core != null) {
            // Final backup (bounded) before the git thread is torn down;
            // the Discord notifier gets a moment to flush its webhook POST.
            core.shutdownBackup();
            if (discord != null) {
                discord.close();
                discord = null;
            }
            core.close();
            core = null;
        }
        if (updateTask != null) {
            updateTask.cancel();
            updateTask = null;
        }
        if (updates != null) {
            updates.close();
            updates = null;
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        // Tell permitted players about a pending update as they join.
        UpdateChecker checker = updates;
        McGitCore c = core;
        if (checker == null || checker.latest() == null || c == null
                || !c.config().updateNotifyOnJoin) {
            return;
        }
        Player player = event.getPlayer();
        if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                || player.hasPermission(McGitPermissions.ADMIN)) {
            player.sendMessage(LegacyComponentSerializer.legacyAmpersand()
                    .deserialize(PREFIX + messages.t("update.available",
                            "latest", checker.latest().tag(),
                            "current", version(),
                            "url", checker.latest().url())));
        }
    }

    /**
     * Async {@code /mcgit reload}: {@code core.close()} can block ~15s
     * waiting for an in-flight backup — it must never run on a Netty event
     * loop. The close is pure core (safe on any thread); the rebuild hops
     * back onto the proxy scheduler because it touches the command manager.
     * The returned future completes on the scheduler thread once live.
     */
    CompletableFuture<Void> reloadCoreAsync() {
        if (!reloadInProgress.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("reload already in progress"));
        }
        McGitCore old = core;
        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture.runAsync(() -> {
                    try {
                        if (old != null) {
                            old.close();
                        }
                    } catch (Throwable t) {
                        logger.warn("Error while closing McGit core: {}", t.toString());
                    }
                })
                .thenRun(() -> {
                    if (disabled) {
                        // Proxy stopped while the old core was closing —
                        // rebuilding now would leak a live git thread.
                        reloadInProgress.set(false);
                        result.completeExceptionally(new IllegalStateException(
                                "McGit is disabled"));
                        return;
                    }
                    try {
                        proxy.getScheduler().buildTask(this, () -> {
                            try {
                                if (disabled) {
                                    result.completeExceptionally(new IllegalStateException(
                                            "McGit is disabled"));
                                    return;
                                }
                                rebuildCore();
                                result.complete(null);
                            } catch (Exception e) {
                                logger.warn("McGit reload failed: {}", e.toString());
                                result.completeExceptionally(e);
                            } finally {
                                reloadInProgress.set(false);
                            }
                        }).schedule();
                    } catch (RuntimeException e) {
                        // Scheduler rejected the task during shutdown.
                        reloadInProgress.set(false);
                        result.completeExceptionally(e);
                    }
                });
        return result;
    }

    /** Scheduler-thread half of reload: new core + rescheduled hooks. */
    private void rebuildCore() throws IOException {
        core = new McGitCore(serverRoot, dataDirectory.resolve("mcgit.yml"),
                new VelocityLogger(logger));
        core.setEnvSupplier(() -> new EnvSnapshot(
                EnvSnapshot.localHostname(), null, "velocity"));
        core.setVersionSupplier(this::version);
        core.setPlatformExecutor(r -> proxy.getScheduler()
                .buildTask(this, r::run).schedule());
        core.start();
        scheduleAutoBackup();
        startDiscord();
        startUpdateChecker();
        reloadMessages();
        syncAliases(); // re-registers aliases after config reload
    }

    /**
     * Registers the configured {@code commands.aliases} (/git, /mg, custom)
     * as extra Velocity commands. Aliases that collide with existing
     * commands are skipped with a warning; {@code /mcgit} itself is
     * unaffected.
     */
    private void syncAliases() {
        for (String alias : registeredAliases) {
            proxy.getCommandManager().unregister(alias);
        }
        registeredAliases.clear();
        McGitCore c = core;
        if (c == null || command == null) {
            return;
        }
        for (String alias : c.config().commandAliases) {
            try {
                proxy.getCommandManager().register(
                        proxy.getCommandManager().metaBuilder(alias)
                                .plugin(this).build(),
                        command);
                registeredAliases.add(alias);
            } catch (IllegalArgumentException e) {
                logger.warn("Command alias /{} is already taken — skipped", alias);
            }
        }
        if (!registeredAliases.isEmpty()) {
            logger.info("Command aliases registered: /{}",
                    String.join(", /", registeredAliases));
        }
    }

    /**
     * (Re)loads {@code languages/<locale>.yml} for the configured
     * {@code mcgit.yml → language}. Safe to call on any thread.
     */
    void reloadMessages() {
        String locale = core != null && core.config() != null
                ? core.config().language : LanguageManager.DEFAULT_LOCALE;
        reloadMessages(locale);
    }

    /** Loads {@code languages/<locale>.yml} immediately (used by /mcgit lang). */
    void reloadMessages(String locale) {
        LanguageManager lm = new LanguageManager(dataDirectory);
        try {
            lm.ensureDefaults(new VelocityLogger(logger));
        } catch (IOException e) {
            logger.warn("Could not create languages/ dir: {}", e.getMessage());
        }
        activeLocale = locale;
        messages = lm.load(locale, new VelocityLogger(logger));
    }

    /** Locale currently loaded into {@link #messages}. */
    String currentLocale() {
        return activeLocale;
    }

    /** Locales with a loadable {@code languages/<code>.yml} file, live-scanned. */
    java.util.List<String> availableLanguages() {
        return LanguageFiles.available(
                new LanguageManager(dataDirectory).dir());
    }

    /** Prefix-filtered language codes for tab-completion. */
    java.util.List<String> languageCompletions(String prefix) {
        String p = prefix == null ? "" : prefix.toLowerCase(java.util.Locale.ROOT);
        return availableLanguages().stream()
                .filter(l -> l.toLowerCase(java.util.Locale.ROOT).startsWith(p))
                .toList();
    }

    /**
     * {@code /mcgit lang <locale>}: persists the choice and swaps the message
     * bundle immediately.
     *
     * @return the canonical locale applied, or {@code null} when no
     *         {@code languages/*.yml} file matches {@code input}
     */
    String applyLanguage(String input) throws IOException {
        String match = LanguageFiles.match(input, availableLanguages());
        if (match == null) {
            return null;
        }
        LanguageFiles.updateLanguage(
                dataDirectory.resolve("mcgit.yml"),
                dataDirectory.resolve("secrets.local.yml"),
                match);
        reloadMessages(match);
        return match;
    }

    /** Creates the Discord notifier (discord.yml) for the current core. */
    private void startDiscord() {
        if (discord != null) {
            discord.close();
        }
        discord = new DiscordNotifier(
                dataDirectory.resolve("discord.yml"),
                new VelocityLogger(logger),
                proxy.getVersion().getName(), "velocity", core);
        core.addBackupListener(discord);
    }

    /**
     * Starts the GitHub release check: one immediate async check plus a
     * repeating scheduler task. The HTTP work runs on the checker's own
     * thread, so the Velocity task only ever submits a future.
     */
    private void startUpdateChecker() {
        if (updateTask != null) {
            updateTask.cancel();
            updateTask = null;
        }
        if (updates != null) {
            updates.close();
        }
        McGitConfig cfg = core.config();
        if (!cfg.updateCheckEnabled) {
            updates = null;
            return;
        }
        updates = new UpdateChecker(version(), new VelocityLogger(logger));
        checkForUpdates();
        int hours = cfg.updateCheckIntervalHours;
        if (hours > 0) {
            Duration interval = Duration.ofHours(hours);
            updateTask = proxy.getScheduler()
                    .buildTask(this, this::checkForUpdates)
                    .delay(interval).repeat(interval).schedule();
        }
    }

    /** Fires one async check; announces any newer release to players. */
    private void checkForUpdates() {
        UpdateChecker u = updates;
        if (u == null) {
            return;
        }
        u.check().thenAccept(info -> {
            if (info != null) {
                announceUpdate(info);
            }
        });
    }

    /** Logs to console and messages permitted online players about the update. */
    private void announceUpdate(UpdateChecker.UpdateInfo info) {
        McGitConfig cfg = core != null ? core.config() : null;
        // WARN level; color codes stripped — console loggers print them raw.
        logger.warn(ConsoleText.strip(messages.t("update.console",
                "latest", info.tag(), "current", version(), "url", info.url())));
        if (cfg == null || !cfg.updateNotifyPlayers) {
            return;
        }
        String message = PREFIX + messages.t("update.available",
                "latest", info.tag(), "current", version(), "url", info.url());
        for (Player player : proxy.getAllPlayers()) {
            if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                    || player.hasPermission(McGitPermissions.ADMIN)) {
                player.sendMessage(LegacyComponentSerializer.legacyAmpersand()
                        .deserialize(message));
            }
        }
    }

    /** Plugin version from the {@code @Plugin} annotation literal. */
    String version() {
        Plugin annotation = getClass().getAnnotation(Plugin.class);
        return annotation != null ? annotation.version() : "unknown";
    }

    /** Localized UI strings for the configured {@code language}. */
    Messages messages() {
        return messages;
    }

    UpdateChecker updates() {
        return updates;
    }

    McGitCore core() {
        return core;
    }

    /** Prefix in legacy {@code &} codes — rendered via legacyAmpersand(). */
    static final String PREFIX = "&8[&bMcGit&8]&7 ";
}
