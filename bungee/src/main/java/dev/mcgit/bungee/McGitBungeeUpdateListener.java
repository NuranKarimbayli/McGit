package dev.mcgit.bungee;

import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.UpdateChecker;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.event.PostLoginEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.event.EventHandler;

/** Tells permitted players about a pending McGit update when they join. */
final class McGitBungeeUpdateListener implements Listener {

    private final McGitBungeePlugin plugin;

    McGitBungeeUpdateListener(McGitBungeePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPostLogin(PostLoginEvent event) {
        UpdateChecker checker = plugin.updates();
        McGitCore core = plugin.core();
        if (checker == null || checker.latest() == null || core == null
                || !core.config().updateNotifyOnJoin) {
            return;
        }
        ProxiedPlayer player = event.getPlayer();
        if (player.hasPermission(McGitPermissions.UPDATE_NOTIFY)
                || player.hasPermission(McGitPermissions.ADMIN)) {
            player.sendMessage(net.md_5.bungee.api.chat.TextComponent
                    .fromLegacyText(McGitBungeeCommand.color(
                            plugin.prefix() + plugin.messages().t("update.available",
                                    "latest", checker.latest().tag(),
                                    "current", plugin.version(),
                                    "url", checker.latest().url()))));
        }
    }
}
