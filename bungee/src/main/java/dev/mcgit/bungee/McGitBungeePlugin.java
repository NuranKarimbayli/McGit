package dev.mcgit.bungee;

import dev.mcgit.core.BackupResult;
import dev.mcgit.core.BackupTrigger;
import dev.mcgit.core.DiscordNotifier;
import dev.mcgit.core.McGitConfig;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPaths;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.UpdateChecker;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.api.scheduler.ScheduledTask;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * BungeeCord/Waterfall adapter for McGit. Like Velocity, the proxy owns no
 * worlds, so no {@link dev.mcgit.core.WorldSaver} is registered.
 */
public final class McGitBungeePlugin extends Plugin {

    private volatile McGitCore core;
    private Path serverRoot;
    private ScheduledTask autoBackupTask;
    private DiscordNotifier discord;
    private UpdateChecker updates;
    private ScheduledTask updateTask;

    @Override
    public void onEnable() {
        // plugins/McGit -> plugins -> proxy root
        serverRoot = McGitPaths.serverRoot(getDataFolder().toPath());
        Path configFile = getDataFolder().toPath().resolve("mcgit.yml");

        core = new McGitCore(serverRoot, configFile, new BungeeLogger(getLogger()));
        try {
            core.start();
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "McGit failed to start", e);
        }

        getProxy().getPluginManager().registerCommand(this, new McGitBungeeCommand(this));

        scheduleAutoBackup();
        startDiscord();
        startUpdateChecker();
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
        int minutes = core.config().autoBackupIntervalMinutes;
        if (minutes <= 0) {
            return;
        }
        autoBackupTask = getProxy().getScheduler().schedule(this,
                this::runScheduledBackup, minutes, minutes, TimeUnit.MINUTES);
        getLogger().info("Auto-backup scheduled every " + minutes + " minute(s)");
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

    void reloadCore() throws IOException {
        if (core != null) {
            core.close();
        }
        core = new McGitCore(serverRoot,
                getDataFolder().toPath().resolve("mcgit.yml"), new BungeeLogger(getLogger()));
        core.start();
        scheduleAutoBackup();
        startDiscord();
        startUpdateChecker();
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
        getLogger().info(info.describe(version()));
        if (cfg == null || !cfg.updateNotifyPlayers) {
            return;
        }
        String message = prefix() + "§e" + info.describe(version());
        for (ProxiedPlayer player : getProxy().getPlayers()) {
            if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                    || player.hasPermission(McGitPermissions.ADMIN)) {
                player.sendMessage(TextComponent.fromLegacyText(message));
            }
        }
    }

    /** Plugin version from plugin.yml ({@code ${version}} is filtered at build). */
    String version() {
        return getDescription().getVersion();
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
