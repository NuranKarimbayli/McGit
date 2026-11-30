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
import dev.mcgit.core.DiscordNotifier;
import dev.mcgit.core.McGitConfig;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPaths;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.UpdateChecker;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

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
        version = "0.2.12",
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
    private DiscordNotifier discord;
    private UpdateChecker updates;
    private ScheduledTask updateTask;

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
        try {
            core.start();
        } catch (IOException e) {
            logger.error("McGit failed to start: {}", e.getMessage(), e);
            return;
        }

        proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("mcgit").plugin(this).build(),
                new McGitVelocityCommand(this));

        scheduleAutoBackup();
        startDiscord();
        startUpdateChecker();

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
        int minutes = core.config().autoBackupIntervalMinutes;
        if (minutes <= 0) {
            return;
        }
        Duration interval = Duration.ofMinutes(minutes);
        autoBackupTask = proxy.getScheduler()
                .buildTask(this, this::runScheduledBackup)
                .delay(interval).repeat(interval).schedule();
        logger.info("Auto-backup scheduled every {} minute(s)", minutes);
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
            player.sendRichMessage(PREFIX + "<yellow>"
                    + checker.latest().describe(version()));
        }
    }

    void reloadCore() throws IOException {
        if (core != null) {
            core.close();
        }
        core = new McGitCore(serverRoot, dataDirectory.resolve("mcgit.yml"),
                new VelocityLogger(logger));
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
        logger.info(info.describe(version()));
        if (cfg == null || !cfg.updateNotifyPlayers) {
            return;
        }
        String message = PREFIX + "<yellow>" + info.describe(version());
        for (Player player : proxy.getAllPlayers()) {
            if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                    || player.hasPermission(McGitPermissions.ADMIN)) {
                player.sendRichMessage(message);
            }
        }
    }

    /** Plugin version from the {@code @Plugin} annotation literal. */
    String version() {
        Plugin annotation = getClass().getAnnotation(Plugin.class);
        return annotation != null ? annotation.version() : "unknown";
    }

    UpdateChecker updates() {
        return updates;
    }

    McGitCore core() {
        return core;
    }

    /** MiniMessage prefix shared by all command replies. */
    static final String PREFIX = "<dark_gray>[<aqua>McGit</aqua><dark_gray>]</dark_gray> <gray>";
}
