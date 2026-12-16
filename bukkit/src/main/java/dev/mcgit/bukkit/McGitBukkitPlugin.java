package dev.mcgit.bukkit;

import dev.mcgit.core.BackupResult;
import dev.mcgit.core.BackupTrigger;
import dev.mcgit.core.ConsoleText;
import dev.mcgit.core.DebouncedBackup;
import dev.mcgit.core.DiscordNotifier;
import dev.mcgit.core.EnvSnapshot;
import dev.mcgit.core.McGitConfig;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.LanguageFiles;
import dev.mcgit.core.LanguageManager;
import dev.mcgit.core.McGitPaths;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.Messages;
import dev.mcgit.core.UpdateChecker;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.Sound;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Spigot/Paper adapter for McGit. The plugin data folder is
 * {@code plugins/McGit}; the git repository root is the server root
 * (two levels up). mcgit.yml and the git repo's .gitignore live there.
 */
public final class McGitBukkitPlugin extends JavaPlugin {

    private volatile McGitCore core;
    private Path serverRoot;
    private Sync.Cancelable autoBackupTask;
    private DebouncedBackup debouncer;
    private BossBarManager bossBars;
    private DiscordNotifier discord;
    private UpdateChecker updates;
    private Sync.Cancelable updateTask;
    private volatile Messages messages = Messages.empty();
    private volatile String activeLocale = LanguageManager.DEFAULT_LOCALE;
    private McGitCommand executor;
    /** Alias name → the Command instance we registered (for safe removal). */
    private final Map<String, Command> registeredAliases = new java.util.LinkedHashMap<>();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean();
    /** Set by {@link #onDisable} — a queued reload rebuild must not resurrect the core. */
    private volatile boolean disabled;

    @Override
    public void onEnable() {
        serverRoot = McGitPaths.serverRoot(getDataFolder().toPath());
        Path configFile = getDataFolder().toPath().resolve("mcgit.yml");

        core = new McGitCore(serverRoot, configFile, new BukkitLogger(getLogger()));
        core.setWorldSaver(this::saveAllWorlds);
        core.setEnvSupplier(McGitBukkitPlugin::bukkitEnv);
        core.setVersionSupplier(() -> getDescription().getVersion());
        core.setPlatformExecutor(r -> Sync.run(this, r));

        try {
            core.start();
        } catch (IOException e) {
            getLogger().severe("Failed to start McGit: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        executor = new McGitCommand(this);
        PluginCommand mcgit = getCommand("mcgit");
        if (mcgit == null) {
            getLogger().severe("mcgit command missing from plugin.yml");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        mcgit.setExecutor(executor);
        mcgit.setTabCompleter(executor);
        syncAliases();

        reloadMessages();
        scheduleAutoBackup();
        startBossBar();
        startDiscord();
        startUpdateChecker();
        Bukkit.getPluginManager().registerEvents(new UpdateNotifyListener(this), this);

        getLogger().info("McGit enabled — server root: " + serverRoot
                + ", branch: " + core.config().branch);
    }

    /**
     * Registers the repeating backup task on the global-region scheduler
     * (main thread on classic Bukkit/Paper — Folia has no main thread).
     * backupNow() must run there so WorldSaver is safe; the git work itself
     * still happens on the core's async thread.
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
            long periodTicks = minutes * 60L * 20L;
            autoBackupTask = Sync.timer(this, periodTicks, periodTicks,
                    this::runScheduledBackup);
            getLogger().info("Auto-backup scheduled every " + minutes + " minute(s)");
            return;
        }
        // Debounced: poll for worktree changes every check-minutes; fire when
        // the change signature settles for settle-minutes or max-wait hits.
        debouncer = new DebouncedBackup(cfg.debounceSettleMinutes, minutes);
        long periodTicks = cfg.debounceCheckMinutes * 60L * 20L;
        autoBackupTask = Sync.timer(this, periodTicks, periodTicks,
                this::runDebouncedCheck);
        getLogger().info("Debounced auto-backup: check every " + cfg.debounceCheckMinutes
                + " min, settle " + cfg.debounceSettleMinutes
                + " min, max-wait " + minutes + " min");
    }

    /**
     * One debounced poll. {@code changeSignature()} completes on the git
     * thread where {@link DebouncedBackup#tick} is safe to run; the actual
     * backup is marshalled back to the main thread for WorldSaver safety.
     */
    private void runDebouncedCheck() {
        McGitCore c = core;
        DebouncedBackup d = debouncer;
        if (c == null || d == null) {
            return;
        }
        c.changeSignature().thenAccept(sig -> {
            // Guard against a stale debouncer: /mcgit reload swaps the
            // instance — an in-flight callback must not fire on the new core.
            if (debouncer == d && d.tick(sig != null, sig, System.nanoTime())) {
                Sync.run(this, this::runScheduledBackup);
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
            // Final backup (bounded) before the git thread is torn down —
            // the BossBar stays attached so players see it finish, and the
            // Discord notifier gets a moment to flush its webhook POST.
            core.shutdownBackup();
            if (discord != null) {
                discord.close();
                discord = null;
            }
            core.close();
            core = null;
        }
        if (bossBars != null) {
            bossBars.cleanup();
            bossBars = null;
        }
        if (updateTask != null) {
            updateTask.cancel();
            updateTask = null;
        }
        if (updates != null) {
            updates.close();
            updates = null;
        }
        unregisterAliases();
    }

    /** Persists all worlds and player data; runs on the main thread. */
    private void saveAllWorlds() {
        if (Sync.isFolia()) {
            // Folia: World#save() must run on a ticking region thread —
            // calling it from the command/global thread dies inside
            // ChunkHolderManager ("getTickingRegion() is null") and aborts
            // every backup. There is no globally consistent save moment on
            // Folia anyway; the chunk system persists continuously and
            // world*/ is gitignored by default, so skip the manual flush.
            return;
        }
        for (World world : Bukkit.getWorlds()) {
            world.save();
        }
        Bukkit.savePlayers();
    }

    /**
     * Commit-template environment for Bukkit. Runs on the git thread —
     * {@code Bukkit.getWorlds()} is guarded separately so a platform/API
     * failure degrades only {@code {worlds-count}} (→ "n/a") instead of
     * falling back the whole snapshot to "unknown"s.
     */
    private static EnvSnapshot bukkitEnv() {
        Integer worlds = null;
        try {
            worlds = Bukkit.getWorlds().size();
        } catch (Throwable ignored) {
            // Folia/edge APIs may refuse off-region access — degrade gracefully.
        }
        return new EnvSnapshot(EnvSnapshot.localHostname(), worlds, "bukkit");
    }

    /**
     * Async {@code /mcgit reload}: {@code core.close()} can block ~15s
     * waiting for an in-flight backup — it must never run on the command or
     * global-region thread. The close itself is pure core (safe on any
     * thread); the rebuild hops back to the platform thread because it
     * touches the command map and schedulers. The returned future completes
     * on the platform thread once the new core is live.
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
                        getLogger().warning("Error while closing McGit core: " + t);
                    }
                })
                .thenRun(() -> {
                    if (disabled) {
                        // Server stopped while the old core was closing —
                        // rebuilding now would leak a live git thread and
                        // schedulers on a disabled plugin.
                        reloadInProgress.set(false);
                        result.completeExceptionally(new IllegalStateException(
                                "McGit is disabled"));
                        return;
                    }
                    try {
                        Sync.run(this, () -> {
                            try {
                                if (disabled) {
                                    result.completeExceptionally(
                                            new IllegalStateException("McGit is disabled"));
                                    return;
                                }
                                rebuildCore();
                                result.complete(null);
                            } catch (Exception e) {
                                getLogger().warning("McGit reload failed: " + e);
                                result.completeExceptionally(e);
                            } finally {
                                reloadInProgress.set(false);
                            }
                        });
                    } catch (RuntimeException e) {
                        // Scheduler rejected the task (plugin disabling) —
                        // complete the future instead of hanging the caller.
                        reloadInProgress.set(false);
                        result.completeExceptionally(e);
                    }
                });
        return result;
    }

    /** Platform-thread half of reload: new core + rescheduled hooks. */
    private void rebuildCore() throws IOException {
        core = new McGitCore(serverRoot,
                getDataFolder().toPath().resolve("mcgit.yml"), new BukkitLogger(getLogger()));
        core.setWorldSaver(this::saveAllWorlds);
        core.setEnvSupplier(McGitBukkitPlugin::bukkitEnv);
        core.setVersionSupplier(() -> getDescription().getVersion());
        core.setPlatformExecutor(r -> Sync.run(this, r));
        core.start();
        reloadMessages();
        syncAliases(); // re-registers /git, /mg, ... after config reload
        scheduleAutoBackup(); // cancels any previous timer before re-registering
        startBossBar();
        startDiscord();
        startUpdateChecker();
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
            lm.ensureDefaults(new BukkitLogger(getLogger()));
        } catch (IOException e) {
            getLogger().warning("Could not create languages/ dir: " + e.getMessage());
        }
        activeLocale = locale;
        messages = lm.load(locale, new BukkitLogger(getLogger()));
    }

    /** Locale currently loaded into {@link #messages} (may differ from mcgit.yml until reload). */
    String currentLocale() {
        return activeLocale;
    }

    /** Locales with a loadable {@code languages/<code>.yml} file, live-scanned. */
    List<String> availableLanguages() {
        return LanguageFiles.available(
                new LanguageManager(getDataFolder().toPath()).dir());
    }

    /** Prefix-filtered language codes for tab-completion. */
    List<String> languageCompletions(String prefix) {
        String p = prefix == null ? "" : prefix.toLowerCase(java.util.Locale.ROOT);
        return availableLanguages().stream()
                .filter(l -> l.toLowerCase(java.util.Locale.ROOT).startsWith(p))
                .toList();
    }

    /**
     * {@code /mcgit lang <locale>}: persists the choice into mcgit.yml (or
     * secrets.local.yml when it owns the key) and swaps the message bundle
     * immediately — no {@code /mcgit reload} needed.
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

    /** Creates the BossBar UI and hooks it to the current core's listener. */
    private void startBossBar() {
        if (bossBars != null) {
            bossBars.cleanup();
        }
        bossBars = new BossBarManager(this,
                getDataFolder().toPath().resolve("bossbar.yml"), core);
        core.addBackupListener(bossBars);
    }

    /** Creates the Discord notifier (discord.yml) for the current core. */
    private void startDiscord() {
        if (discord != null) {
            discord.close();
        }
        discord = new DiscordNotifier(
                getDataFolder().toPath().resolve("discord.yml"),
                new BukkitLogger(getLogger()),
                Bukkit.getServer().getName(), "bukkit", core);
        core.addBackupListener(discord);
    }

    /**
     * Starts the GitHub release check: one immediate async check plus a
     * repeating timer. The HTTP work runs on the checker's own thread, so
     * the Bukkit timer only ever submits a future.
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
        updates = new UpdateChecker(version(), new BukkitLogger(getLogger()));
        checkForUpdates();
        int hours = cfg.updateCheckIntervalHours;
        if (hours > 0) {
            long periodTicks = hours * 3600L * 20L;
            updateTask = Sync.timer(this, periodTicks, periodTicks,
                    this::checkForUpdates);
        }
    }

    /** Fires one async check; announces any newer release on the main thread. */
    private void checkForUpdates() {
        UpdateChecker u = updates;
        if (u == null) {
            return;
        }
        u.check().thenAccept(info -> {
            if (info != null) {
                Sync.run(this, () -> announceUpdate(info));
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
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                    || player.hasPermission(McGitPermissions.ADMIN)) {
                // Player-bound send — entity scheduler on Folia.
                Sync.forPlayer(this, player, () -> player.sendMessage(
                        ChatColor.translateAlternateColorCodes('&', message)));
            }
        }
    }

    /**
     * Registers the configured {@code commands.aliases} (/git, /mg, custom)
     * on the server's CommandMap. Bukkit has no public API for runtime
     * command registration, so this goes through CraftBukkit internals via
     * reflection — a graceful no-op with a warning on forks where it fails.
     * Must run on the main thread.
     */
    private void syncAliases() {
        unregisterAliases();
        McGitCore c = core;
        if (c == null || executor == null) {
            return;
        }
        List<String> aliases = c.config().commandAliases;
        if (aliases.isEmpty()) {
            return;
        }
        try {
            Object server = Bukkit.getServer();
            Method getMap = server.getClass().getMethod("getCommandMap");
            getMap.setAccessible(true);
            Object map = getMap.invoke(server);
            Method register = map.getClass().getMethod("register", String.class, Command.class);
            register.setAccessible(true);
            for (String alias : aliases) {
                Command cmd = new Command(alias) {
                    @Override
                    public boolean execute(org.bukkit.command.CommandSender sender,
                                           String label, String[] args) {
                        return executor.onCommand(sender, this, label, args);
                    }

                    @Override
                    public java.util.List<String> tabComplete(
                            org.bukkit.command.CommandSender sender, String label,
                            String[] args) {
                        // Same completer as /mcgit — permission-filtered.
                        return executor.onTabComplete(sender, this, label, args);
                    }
                };
                // No setPermission: the base mcgit.use gate lives in
                // McGitCommand so mcgit.admin satisfies it too (admin
                // implies every node, including the command gate itself).
                register.invoke(map, "mcgit", cmd);
                registeredAliases.put(alias, cmd);
            }
            getLogger().info("Command aliases registered: /" + String.join(", /", registeredAliases.keySet()));
        } catch (Exception e) {
            getLogger().warning("Could not register command aliases ("
                    + String.join(", ", aliases) + "): " + e.getMessage());
        }
    }

    /**
     * Removes alias commands previously registered via {@link #syncAliases()}.
     * Only entries that still point at OUR Command instance are removed —
     * if another plugin later claimed the same label we must not delete
     * their mapping.
     */
    @SuppressWarnings("unchecked")
    private void unregisterAliases() {
        if (registeredAliases.isEmpty()) {
            return;
        }
        try {
            Object server = Bukkit.getServer();
            Method getMap = server.getClass().getMethod("getCommandMap");
            getMap.setAccessible(true);
            Object map = getMap.invoke(server);
            Method getKnown = map.getClass().getMethod("getKnownCommands");
            getKnown.setAccessible(true);
            Map<String, Command> known = (Map<String, Command>) getKnown.invoke(map);
            for (Map.Entry<String, Command> e : registeredAliases.entrySet()) {
                String alias = e.getKey();
                if (known.get(alias) == e.getValue()) {
                    known.remove(alias);
                }
                if (known.get("mcgit:" + alias) == e.getValue()) {
                    known.remove("mcgit:" + alias);
                }
            }
            // Clear only on success — if removal threw partway, keep the
            // entries so the next syncAliases retries unregistering the
            // aliases that DID get registered (otherwise they leak).
            registeredAliases.clear();
        } catch (Exception e) {
            getLogger().fine("Alias unregister skipped: " + e.getMessage());
        }
    }

    /**
     * Plays the configured error sound for a player sender (Bukkit/Paper
     * only). Proxies have no sound API and never call this. Invalid sound
     * names fall back to {@code ENTITY_VILLAGER_NO}.
     */
    void playErrorSound(org.bukkit.command.CommandSender sender) {
        if (!(sender instanceof Player player)) {
            return;
        }
        McGitCore c = core;
        if (c == null) {
            return;
        }
        McGitConfig cfg = c.config();
        if (!cfg.errorSoundEnabled) {
            return;
        }
        try {
            player.playSound(player.getLocation(), Sound.valueOf(cfg.errorSound),
                    cfg.errorSoundVolume, cfg.errorSoundPitch);
        } catch (IllegalArgumentException e) {
            try {
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO,
                        cfg.errorSoundVolume, cfg.errorSoundPitch);
            } catch (Throwable ignored) {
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
