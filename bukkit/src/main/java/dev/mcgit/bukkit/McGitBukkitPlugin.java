package dev.mcgit.bukkit;

import dev.mcgit.core.BackupResult;
import dev.mcgit.core.BackupTrigger;
import dev.mcgit.core.DiscordNotifier;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPaths;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Spigot/Paper adapter for McGit. The plugin data folder is
 * {@code plugins/McGit}; the git repository root is the server root
 * (two levels up). mcgit.yml and the git repo's .gitignore live there.
 */
public final class McGitBukkitPlugin extends JavaPlugin {

    private volatile McGitCore core;
    private Path serverRoot;
    private BukkitTask autoBackupTask;
    private BossBarManager bossBars;
    private DiscordNotifier discord;

    @Override
    public void onEnable() {
        serverRoot = McGitPaths.serverRoot(getDataFolder().toPath());
        Path configFile = getDataFolder().toPath().resolve("mcgit.yml");

        core = new McGitCore(serverRoot, configFile, new BukkitLogger(getLogger()));
        core.setWorldSaver(this::saveAllWorlds);

        try {
            core.start();
        } catch (IOException e) {
            getLogger().severe("Failed to start McGit: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        McGitCommand command = new McGitCommand(this);
        PluginCommand mcgit = getCommand("mcgit");
        if (mcgit == null) {
            getLogger().severe("mcgit command missing from plugin.yml");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        mcgit.setExecutor(command);
        mcgit.setTabCompleter(command);

        scheduleAutoBackup();
        startBossBar();
        startDiscord();

        getLogger().info("McGit enabled — server root: " + serverRoot
                + ", branch: " + core.config().branch);
    }

    /**
     * Registers the repeating backup task on the main-thread scheduler.
     * backupNow() must run on the main thread so WorldSaver is safe; the git
     * work itself still happens on the core's async thread.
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
        long periodTicks = minutes * 60L * 20L;
        autoBackupTask = Bukkit.getScheduler().runTaskTimer(this, this::runScheduledBackup,
                periodTicks, periodTicks);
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
    }

    /** Persists all worlds and player data; runs on the main thread. */
    private void saveAllWorlds() {
        for (World world : Bukkit.getWorlds()) {
            world.save();
        }
        Bukkit.savePlayers();
    }

    /** Rebuilds the core (used by /mcgit reload). Caller is on the main thread. */
    void reloadCore() throws IOException {
        if (core != null) {
            core.close();
        }
        core = new McGitCore(serverRoot,
                getDataFolder().toPath().resolve("mcgit.yml"), new BukkitLogger(getLogger()));
        core.setWorldSaver(this::saveAllWorlds);
        core.start();
        scheduleAutoBackup(); // cancels any previous timer before re-registering
        startBossBar();
        startDiscord();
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

    McGitCore core() {
        return core;
    }

    String prefix() {
        return "§8[§bMcGit§8] §7";
    }
}
