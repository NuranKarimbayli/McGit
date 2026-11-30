package dev.mcgit.bukkit;

import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.UpdateChecker;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/** Tells permitted players about a pending McGit update when they join. */
final class UpdateNotifyListener implements Listener {

    private final McGitBukkitPlugin plugin;

    UpdateNotifyListener(McGitBukkitPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UpdateChecker checker = plugin.updates();
        if (checker == null || checker.latest() == null) {
            return;
        }
        McGitCore core = plugin.core();
        if (core == null || !core.config().updateNotifyOnJoin) {
            return;
        }
        Player player = event.getPlayer();
        if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                || player.hasPermission(McGitPermissions.ADMIN)) {
            player.sendMessage(ChatColor.translateAlternateColorCodes('&',
                    plugin.prefix() + plugin.messages().t("update.available",
                            "latest", checker.latest().tag(),
                            "current", plugin.version(),
                            "url", checker.latest().url())));
        }
    }
}
