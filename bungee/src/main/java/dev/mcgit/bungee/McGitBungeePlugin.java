package dev.mcgit.bungee;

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
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.api.scheduler.ScheduledTask;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/**
 * BungeeCord/Waterfall adapter for McGit. Like Velocity, the proxy owns no
 * worlds, so no {@link dev.mcgit.core.WorldSaver} is registered.
 */
public final class McGitBungeePlugin extends Plugin {

    private volatile McGitCore core;
    private Path serverRoot;
    private ScheduledTask autoBackupTask;
    private DebouncedBackup debouncer;
    private DiscordNotifier discord;
    private UpdateChecker updates;
    private ScheduledTask updateTask;
    private volatile Messages messages = Messages.empty();
    private volatile String activeLocale = LanguageManager.DEFAULT_LOCALE;
    private final java.util.List<net.md_5.bungee.api.plugin.Command> aliasCommands =
            new java.util.ArrayList<>();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean();
    /** Set by {@link #onDisable} — a queued reload rebuild must not resurrect the core. */
    private volatile boolean disabled;

    @Override
    public void onEnable() {
        // plugins/McGit -> plugins -> proxy root
        serverRoot = McGitPaths.serverRoot(getDataFolder().toPath());
        Path configFile = getDataFolder().toPath().resolve("mcgit.yml");

        core = new McGitCore(serverRoot, configFile, new BungeeLogger(getLogger()));
        core.setEnvSupplier(() -> new EnvSnapshot(
                EnvSnapshot.localHostname(), null, "bungee"));
        core.setVersionSupplier(this::version);
        core.setPlatformExecutor(r -> getProxy().getScheduler()
                .schedule(this, r, 0, TimeUnit.MILLISECONDS));
        try {
            core.start();
        } catch (IOException e) {
            // Same contract as Velocity: bail before touching core.config()
            // (still null) — continuing would NPE in syncAliases/scheduleAutoBackup.
            getLogger().log(Level.SEVERE, "McGit failed to start", e);
            return;
        }

        getProxy().getPluginManager().registerCommand(this, new McGitBungeeCommand(this));
        syncAliases();

        scheduleAutoBackup();
        startDiscord();
        startUpdateChecker();
        reloadMessages();
        getProxy().getPluginManager().registerListener(this,
                new McGitBungeeUpdateListener(this));

        getLogger().info("McGit enabled — proxy root: " + serverRoot
                + ", branch: " + core.config().branch);
    }

    /**
     * Registers the repeating backup task. No WorldSaver on a proxy, so
     * backupNow() is safe from the scheduler thread.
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
            autoBackupTask = getProxy().getScheduler().schedule(this,
                    this::runScheduledBackup, minutes, minutes, TimeUnit.MINUTES);
            getLogger().info("Auto-backup scheduled every " + minutes + " minute(s)");
            return;
        }
        debouncer = new DebouncedBackup(cfg.debounceSettleMinutes, minutes);
        autoBackupTask = getProxy().getScheduler().schedule(this,
                this::runDebouncedCheck, cfg.debounceCheckMinutes,
                cfg.debounceCheckMinutes, TimeUnit.MINUTES);
        getLogger().info("Debounced auto-backup: check every " + cfg.debounceCheckMinutes
                + " min, settle " + cfg.debounceSettleMinutes
                + " min, max-wait " + minutes + " min");
    }

    /**
     * One debounced poll; {@link DebouncedBackup#tick} runs on the git
     * thread (changeSignature's completion thread) — backupNow() is safe
     * from the scheduler thread on a proxy (no WorldSaver).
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
                getLogger().warning("Scheduled backup " + result.status()
                        + (result.detail() != null ? " — " + result.detail() : ""));
            }
        });
    }

    @Override
    public void onDisable() {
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
        for (net.md_5.bungee.api.plugin.Command cmd : aliasCommands) {
            getProxy().getPluginManager().unregisterCommand(cmd);
        }
        aliasCommands.clear();
    }

    /**
     * Async {@code /mcgit reload}: {@code core.close()} can block ~15s
     * waiting for an in-flight backup — it must never run on a Netty event
     * loop. The close is pure core (safe on any thread); the rebuild hops
     * back onto the proxy scheduler because it touches the plugin manager.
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
                        getLogger().log(Level.WARNING,
                                "Error while closing McGit core", t);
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
                        getProxy().getScheduler().schedule(this, () -> {
                            try {
                                if (disabled) {
                                    result.completeExceptionally(new IllegalStateException(
                                            "McGit is disabled"));
                                    return;
                                }
                                rebuildCore();
                                result.complete(null);
                            } catch (Exception e) {
                                getLogger().log(Level.WARNING, "McGit reload failed", e);
                                result.completeExceptionally(e);
                            } finally {
                                reloadInProgress.set(false);
                            }
                        }, 0, TimeUnit.MILLISECONDS);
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
        core = new McGitCore(serverRoot,
                getDataFolder().toPath().resolve("mcgit.yml"), new BungeeLogger(getLogger()));
        core.setEnvSupplier(() -> new EnvSnapshot(
                EnvSnapshot.localHostname(), null, "bungee"));
        core.setVersionSupplier(this::version);
        core.setPlatformExecutor(r -> getProxy().getScheduler()
                .schedule(this, r, 0, TimeUnit.MILLISECONDS));
        core.start();
        scheduleAutoBackup();
        startDiscord();
        startUpdateChecker();
        reloadMessages();
        syncAliases(); // re-registers aliases after config reload
    }

    /**
     * Registers the configured {@code commands.aliases} (/git, /mg, custom)
     * as extra Bungee commands delegating to the same handler.
     */
    private void syncAliases() {
        for (net.md_5.bungee.api.plugin.Command cmd : aliasCommands) {
            getProxy().getPluginManager().unregisterCommand(cmd);
        }
        aliasCommands.clear();
        McGitCore c = core;
        if (c == null) {
            return;
        }
        java.util.Set<String> existing = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, net.md_5.bungee.api.plugin.Command> e :
                getProxy().getPluginManager().getCommands()) {
            existing.add(e.getKey().toLowerCase(java.util.Locale.ROOT));
        }
        for (String alias : c.config().commandAliases) {
            // BungeeCord's registerCommand can silently claim a name another
            // plugin already owns — skip collisions like Velocity does.
            if (existing.contains(alias.toLowerCase(java.util.Locale.ROOT))) {
                getLogger().warning("Command alias /" + alias
                        + " is already taken — skipped");
                continue;
            }
            net.md_5.bungee.api.plugin.Command cmd =
                    new McGitBungeeCommand(this, alias);
            getProxy().getPluginManager().registerCommand(this, cmd);
            aliasCommands.add(cmd);
        }
        if (!aliasCommands.isEmpty()) {
            getLogger().info("Command aliases registered: /"
                    + aliasCommands.stream()
                            .map(net.md_5.bungee.api.plugin.Command::getName)
                            .reduce((a, b) -> a + ", /" + b).orElse(""));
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
        LanguageManager lm = new LanguageManager(getDataFolder().toPath());
        try {
            lm.ensureDefaults(new BungeeLogger(getLogger()));
        } catch (IOException e) {
            getLogger().warning("Could not create languages/ dir: " + e.getMessage());
        }
        activeLocale = locale;
        messages = lm.load(locale, new BungeeLogger(getLogger()));
    }

    /** Locale currently loaded into {@link #messages}. */
    String currentLocale() {
        return activeLocale;
    }

    /** Locales with a loadable {@code languages/<code>.yml} file, live-scanned. */
    java.util.List<String> availableLanguages() {
        return LanguageFiles.available(
                new LanguageManager(getDataFolder().toPath()).dir());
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
                getDataFolder().toPath().resolve("mcgit.yml"),
                getDataFolder().toPath().resolve("secrets.local.yml"),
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
                getDataFolder().toPath().resolve("discord.yml"),
                new BungeeLogger(getLogger()),
                getProxy().getName(), "bungee", core);
        core.addBackupListener(discord);
    }

    /**
     * Starts the GitHub release check: one immediate async check plus a
     * repeating scheduler task. The HTTP work runs on the checker's own
     * thread, so the Bungee task only ever submits a future.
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
        updates = new UpdateChecker(version(), new BungeeLogger(getLogger()));
        checkForUpdates();
        int hours = cfg.updateCheckIntervalHours;
        if (hours > 0) {
            updateTask = getProxy().getScheduler().schedule(this,
                    this::checkForUpdates, hours, hours, TimeUnit.HOURS);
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
        // WARN level; §/& codes stripped — console loggers print them raw.
        getLogger().warning(ConsoleText.strip(messages.t("update.console",
                "latest", info.tag(), "current", version(), "url", info.url())));
        if (cfg == null || !cfg.updateNotifyPlayers) {
            return;
        }
        String message = prefix() + messages.t("update.available",
                "latest", info.tag(), "current", version(), "url", info.url());
        for (ProxiedPlayer player : getProxy().getPlayers()) {
            if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                    || player.hasPermission(McGitPermissions.ADMIN)) {
                player.sendMessage(TextComponent.fromLegacyText(
                        McGitBungeeCommand.color(message)));
            }
        }
    }

    /** Plugin version from plugin.yml ({@code ${version}} is filtered at build). */
    String version() {
        return getDescription().getVersion();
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

    String prefix() {
        return "§8[§bMcGit§8] §7";
    }
}
