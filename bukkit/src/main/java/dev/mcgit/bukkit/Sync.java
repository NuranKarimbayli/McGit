package dev.mcgit.bukkit;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Scheduler abstraction that works on classic Bukkit/Spigot (single main
 * thread), Paper, and Folia (regionized multithreading — there is no main
 * thread and {@code Bukkit#getScheduler()} throws).
 *
 * <p>paper-api exposes Folia's schedulers on {@link Bukkit} even on non-Folia
 * Paper, where they execute on the main thread; on Spigot the methods do not
 * exist and every call fails — probed once here. When unavailable we fall
 * back to {@link org.bukkit.scheduler.BukkitScheduler}.
 *
 * <p>Threading rules on Folia: world saves, the command map, BossBars, and
 * other server-wide state belong on the <em>global region</em> thread;
 * anything touching a specific player (sendMessage, playSound) belongs on
 * that entity's owning region thread via {@link Entity#getScheduler()}.
 */
final class Sync {

    private static final boolean FOLIA_API = probe();
    private static final boolean FOLIA = probeFolia();

    private Sync() {
    }

    /** True when Folia-style schedulers are usable (Paper or Folia). */
    static boolean modern() {
        return FOLIA_API;
    }

    /**
     * True only on Folia (regionized ticking). Paper ships the global region
     * scheduler too, so {@link #modern()} is not enough — {@code
     * TickRegionScheduler} exists solely in Folia's jar. Probed by name to
     * avoid a hard dependency on Folia-only classes.
     */
    static boolean isFolia() {
        return FOLIA;
    }

    private static boolean probeFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.TickRegionScheduler");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean probe() {
        try {
            return Bukkit.getGlobalRegionScheduler() != null;
        } catch (Throwable t) {
            // Spigot: method absent → NoSuchMethodError/AbstractMethodError.
            return false;
        }
    }

    /** Runs {@code r} on the global region thread (Folia) / main thread. */
    static void run(JavaPlugin plugin, Runnable r) {
        if (FOLIA_API) {
            Bukkit.getGlobalRegionScheduler().execute(plugin, r);
        } else {
            Bukkit.getScheduler().runTask(plugin, r);
        }
    }

    /** Repeating task on the global/main thread; times are in ticks. */
    static Cancelable timer(JavaPlugin plugin, long initialDelayTicks,
                            long periodTicks, Runnable r) {
        if (FOLIA_API) {
            var task = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin,
                    ignored -> r.run(), initialDelayTicks, periodTicks);
            return task::cancel;
        }
        var task = Bukkit.getScheduler().runTaskTimer(plugin, r,
                initialDelayTicks, periodTicks);
        return task::cancel;
    }

    /** One-shot delayed task on the global/main thread; times are in ticks. */
    static Cancelable later(JavaPlugin plugin, long delayTicks, Runnable r) {
        if (FOLIA_API) {
            var task = Bukkit.getGlobalRegionScheduler().runDelayed(plugin,
                    ignored -> r.run(), delayTicks);
            return task::cancel;
        }
        var task = Bukkit.getScheduler().runTaskLater(plugin, r, delayTicks);
        return task::cancel;
    }

    /**
     * Runs {@code r} on the thread that owns {@code player} — the entity's
     * region thread on Folia, the main thread elsewhere. Required for
     * player-bound operations (sendMessage, playSound, teleport…).
     */
    static void forPlayer(JavaPlugin plugin, Player player, Runnable r) {
        if (FOLIA_API) {
            try {
                player.getScheduler().execute(plugin, r, null, 1L);
                return;
            } catch (Throwable ignored) {
                if (FOLIA) {
                    // Entity retired (logged out/despawned mid-dispatch) —
                    // there is no Bukkit#getScheduler() fallback on Folia,
                    // so drop the player-bound work instead of crashing.
                    return;
                }
                // Non-Folia Paper may not implement Entity#getScheduler —
                // fall through to the main-thread scheduler.
            }
        }
        Bukkit.getScheduler().runTask(plugin, r);
    }

    @FunctionalInterface
    interface Cancelable {
        void cancel();
    }
}
