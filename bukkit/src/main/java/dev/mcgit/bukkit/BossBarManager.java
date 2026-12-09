package dev.mcgit.bukkit;

import dev.mcgit.core.BackupListener;
import dev.mcgit.core.BackupPhase;
import dev.mcgit.core.BackupResult;
import dev.mcgit.core.BossBarConfig;
import dev.mcgit.core.BossBarConfigLoader;
import dev.mcgit.core.McGitCore;
import org.bukkit.Bukkit;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Bukkit BossBar progress UI for McGit backups. Implements {@link BackupListener}
 * on the core: phase/result callbacks arrive on the mcgit-git thread (or the
 * caller's thread for world saves) and are marshalled onto the main thread —
 * all BossBar and Sound mutation happens there, never off-thread.
 *
 * <p>Lifecycle: bars are created lazily on the first phase of a backup,
 * animated by a repeating task, switched to a terminal color on completion,
 * and removed after {@code hide-delay-seconds}. {@link #cleanup()} is called
 * on disable/reload so bars can never get stuck.
 */
final class BossBarManager implements BackupListener {

    /** Target progress per active phase (terminal phases jump to 1.0/0.0). */
    private static final Map<BackupPhase, Double> PHASE_PROGRESS =
            new EnumMap<>(Map.of(
                    BackupPhase.SAVING_WORLDS, 0.15,
                    BackupPhase.STAGING, 0.40,
                    BackupPhase.COMMITTING, 0.65,
                    BackupPhase.PUSHING, 0.85));

    private final JavaPlugin plugin;
    private final Path configFile;
    private final McGitCore core;

    private volatile BossBarConfig config;
    /** Phase events queued from non-main threads; drained on the main thread. */
    private final ConcurrentLinkedQueue<BackupPhase> pendingPhases = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<BackupResult> pendingResults = new ConcurrentLinkedQueue<>();

    private BossBar bar;
    private final List<UUID> viewers = new ArrayList<>();
    private Sync.Cancelable animator;
    private Sync.Cancelable drainer;
    private Sync.Cancelable hideTask;

    private BackupPhase currentPhase;
    private double progress;
    private double targetProgress;
    private long startedNanos;
    private String lastCommitId;

    BossBarManager(JavaPlugin plugin, Path configFile, McGitCore core) {
        this.plugin = plugin;
        this.configFile = configFile;
        this.core = core;
        reload();
    }

    /** (Re)loads bossbar.yml. Safe to call from the main thread. */
    void reload() {
        try {
            config = BossBarConfigLoader.loadOrCreate(configFile);
        } catch (Exception e) {
            plugin.getLogger().warning("Failed to load bossbar.yml (" + e.getMessage()
                    + ") — BossBar disabled until next reload.");
            config = BossBarConfig.builder().enabled(false).build();
        }
        plugin.getLogger().info("BossBar " + (config.enabled ? "enabled" : "disabled")
                + " (audience=" + config.audience + ")");
    }

    // ---- BackupListener (any thread) ----

    @Override
    public void onPhase(BackupPhase phase) {
        if (!config.enabled) {
            return;
        }
        pendingPhases.add(phase);
        ensureDrainer();
    }

    @Override
    public void onResult(BackupResult result) {
        if (!config.enabled) {
            return;
        }
        pendingResults.add(result);
        ensureDrainer();
    }

    /** Schedules the main-thread pump if not already running. */
    private void ensureDrainer() {
        if (drainer != null) {
            return;
        }
        try {
            drainer = Sync.timer(plugin, 1L, 1L, this::drain);
        } catch (RuntimeException e) {
            // Server shutting down (IllegalPluginAccessException is a
            // RuntimeException, NOT IllegalStateException) — drop the event.
        }
    }

    /** Main thread: applies queued phase/result events. */
    private void drain() {
        BackupPhase phase;
        while ((phase = pendingPhases.poll()) != null) {
            applyPhase(phase);
        }
        BackupResult result;
        while ((result = pendingResults.poll()) != null) {
            applyResult(result);
        }
        // The drainer stays alive for the whole backup — every event re-arms
        // it via ensureDrainer(), and scheduleHide/cleanup owns shutdown.
    }

    private void stopDrainer() {
        if (drainer != null) {
            drainer.cancel();
            drainer = null;
        }
    }

    // ---- Main-thread state machine ----

    private void applyPhase(BackupPhase phase) {
        BossBarConfig cfg = config;
        if (cfg == null || !cfg.enabled) {
            return;
        }
        boolean terminal = phase == BackupPhase.COMPLETED || phase == BackupPhase.FAILED;
        if (currentPhase == null && !terminal) {
            // Backup starting: build the bar and audience.
            startedNanos = System.nanoTime();
            progress = 0.0;
            lastCommitId = null;
            createBar();
            playSound("on-start");
        } else if (terminal && bar == null) {
            // Terminal event without an active bar (e.g. listener saw only the
            // result) — show a brief result bar anyway.
            startedNanos = System.nanoTime();
            currentPhase = phase;
            createBar();
        }

        currentPhase = phase;
        BossBarConfig.Stage stage = cfg.stage(phase);
        if (bar != null) {
            bar.setTitle(render(stage.title()));
            bar.setColor(parseColor(stage.color()));
            bar.setStyle(parseStyle(stage.style()));
        }
        if (phase == BackupPhase.PUSHING) {
            playSound("on-push");
        }
        targetProgress = terminal
                ? (phase == BackupPhase.COMPLETED ? 1.0 : Math.max(progress, 0.95))
                : PHASE_PROGRESS.getOrDefault(phase, 0.5);
        if (!cfg.animate || terminal) {
            progress = targetProgress;
            if (bar != null) {
                bar.setProgress(clamp(progress));
            }
        }
        ensureAnimator();
    }

    private void applyResult(BackupResult result) {
        lastCommitId = result.commitId() != null && result.commitId().length() >= 7
                ? result.commitId().substring(0, 7) : null;
        boolean ok = result.status() == BackupResult.Status.SUCCESS
                || result.status() == BackupResult.Status.NOTHING_TO_COMMIT;
        playSound(ok ? "on-success" : "on-error");
        if (bar != null) {
            // Refresh terminal title now that {commit} is known.
            BossBarConfig.Stage stage = config.stage(currentPhase != null
                    && (currentPhase == BackupPhase.COMPLETED || currentPhase == BackupPhase.FAILED)
                    ? currentPhase
                    : (ok ? BackupPhase.COMPLETED : BackupPhase.FAILED));
            bar.setTitle(render(stage.title()));
        }
        scheduleHide();
    }

    private void createBar() {
        removeBar();
        viewers.clear();
        viewers.addAll(audiencePlayers());
        if (viewers.isEmpty()) {
            return;
        }
        BossBarConfig.Stage stage = config.stage(currentPhase != null ? currentPhase : BackupPhase.STAGING);
        bar = Bukkit.createBossBar(render(stage.title()), parseColor(stage.color()), parseStyle(stage.style()));
        for (UUID id : viewers) {
            Player p = Bukkit.getPlayer(id);
            if (p != null && p.isOnline()) {
                bar.addPlayer(p);
            }
        }
        if (bar.getPlayers().isEmpty()) {
            removeBar();
        }
    }

    private void removeBar() {
        if (bar != null) {
            bar.removeAll();
            bar = null;
        }
        viewers.clear();
    }

    private void ensureAnimator() {
        if (animator != null || !config.animate || bar == null) {
            return;
        }
        // ~10 updates/sec: ease toward target + refresh {elapsed} in title.
        try {
            animator = Sync.timer(plugin, 2L, 2L, () -> {
                if (bar == null) {
                    return;
                }
                if (Math.abs(progress - targetProgress) > 0.001) {
                    progress += (targetProgress - progress) * 0.15;
                    if (Math.abs(progress - targetProgress) <= 0.001) {
                        progress = targetProgress;
                    }
                }
                bar.setProgress(clamp(progress));
                // Refresh title placeholders that change over time ({elapsed}).
                BossBarConfig.Stage stage = config.stage(currentPhase);
                bar.setTitle(render(stage.title()));
            });
        } catch (RuntimeException e) {
            // Plugin disabled mid-drain — nothing left to animate.
        }
    }

    private void scheduleHide() {
        if (hideTask != null) {
            hideTask.cancel();
        }
        long delayTicks = Math.max(20L, config.hideDelaySeconds * 20L);
        try {
            hideTask = Sync.later(plugin, delayTicks, () -> {
                cleanup();
                stopDrainer();
            });
        } catch (RuntimeException e) {
            // Plugin disabled mid-drain — bar is removed by onDisable anyway.
        }
    }

    /** Removes the bar, cancels tasks. Safe from any thread via Sync. */
    void cleanup() {
        try {
            Sync.run(plugin, () -> {
                stopDrainer();
                if (animator != null) {
                    animator.cancel();
                    animator = null;
                }
                if (hideTask != null) {
                    hideTask.cancel();
                    hideTask = null;
                }
                removeBar();
                currentPhase = null;
                progress = 0;
                targetProgress = 0;
            });
        } catch (RuntimeException e) {
            // Server already stopped — scheduler rejects tasks for disabled
            // plugins with IllegalPluginAccessException (a RuntimeException,
            // not IllegalStateException). Nothing left to clean.
        }
    }

    // ---- Audience / rendering helpers (main thread) ----

    private List<UUID> audiencePlayers() {
        List<UUID> ids = new ArrayList<>();
        BossBarConfig cfg = config;
        for (Player p : Bukkit.getOnlinePlayers()) {
            switch (cfg.audience) {
                case "all" -> ids.add(p.getUniqueId());
                case "permission" -> {
                    if (p.hasPermission(cfg.notifyPermission)) {
                        ids.add(p.getUniqueId());
                    }
                }
                default -> { // ops
                    if (p.isOp()) {
                        ids.add(p.getUniqueId());
                    }
                }
            }
        }
        return ids;
    }

    private String render(String template) {
        if (template == null) {
            return "";
        }
        double elapsedSec = (System.nanoTime() - startedNanos) / 1_000_000_000.0;
        String stageName = currentPhase != null
                ? currentPhase.name().toLowerCase(Locale.ROOT).replace('_', ' ') : "";
        String branch = core.config() != null ? core.config().branch : "";
        String commit = lastCommitId != null ? lastCommitId : "…";
        String pct = String.format(Locale.ROOT, "%.0f", progress * 100);
        return org.bukkit.ChatColor.translateAlternateColorCodes('&',
                template
                .replace("{stage}", stageName)
                .replace("{progress}", pct)
                .replace("{branch}", branch)
                .replace("{commit}", commit)
                .replace("{elapsed}", String.format(Locale.ROOT, "%.0f", elapsedSec))
                .replace("{duration}", String.format(Locale.ROOT, "%.0f", elapsedSec)));
    }

    private void playSound(String event) {
        BossBarConfig.Sound s = config.sound(event);
        if (s == null || !s.isValid() || viewers.isEmpty()) {
            return;
        }
        org.bukkit.Sound sound = parseSound(s.sound());
        if (sound == null) {
            return;
        }
        for (UUID id : viewers) {
            Player p = Bukkit.getPlayer(id);
            if (p != null && p.isOnline()) {
                // Sound is player-bound — entity scheduler on Folia.
                Sync.forPlayer(plugin, p, () -> {
                    try {
                        p.playSound(p.getLocation(), sound,
                                org.bukkit.SoundCategory.MASTER, s.volume(), s.pitch());
                    } catch (Throwable ignored) {
                        // Invalid sound on this server version — skip silently.
                    }
                });
            }
        }
    }

    private static org.bukkit.Sound parseSound(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return org.bukkit.Sound.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static BarColor parseColor(String name) {
        try {
            return BarColor.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            return BarColor.BLUE;
        }
    }

    private static BarStyle parseStyle(String name) {
        try {
            return BarStyle.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            return BarStyle.SOLID;
        }
    }

    private static double clamp(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }
}
