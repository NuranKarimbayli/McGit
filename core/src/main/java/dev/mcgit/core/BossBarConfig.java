package dev.mcgit.core;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * Immutable model for {@code bossbar.yml} — the Bukkit BossBar progress UI.
 * Platform-agnostic: stores stage/sound settings as strings; the Bukkit
 * adapter maps them to {@code BarColor}/{@code BarStyle}/{@code Sound} with
 * fallback on invalid values.
 */
public final class BossBarConfig {

    public record Stage(String title, String color, String style) {
    }

    public record Sound(String sound, float volume, float pitch) {
        public boolean isValid() {
            return sound != null && !sound.isBlank();
        }
    }

    public final boolean enabled;
    /** {@code ops} | {@code all} | {@code permission}. */
    public final String audience;
    public final String notifyPermission;
    /** Seconds the finished bar stays visible before removal. */
    public final int hideDelaySeconds;
    /** Animate progress toward each stage's target instead of jumping. */
    public final boolean animate;
    public final Map<BackupPhase, Stage> stages;
    /** Keys: {@code on-start}, {@code on-push}, {@code on-success}, {@code on-error}. */
    public final Map<String, Sound> sounds;

    private BossBarConfig(Builder b) {
        this.enabled = b.enabled;
        this.audience = b.audience;
        this.notifyPermission = b.notifyPermission;
        this.hideDelaySeconds = b.hideDelaySeconds;
        this.animate = b.animate;
        this.stages = Collections.unmodifiableMap(new EnumMap<>(b.stages));
        this.sounds = Map.copyOf(b.sounds);
    }

    public static BossBarConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public Stage stage(BackupPhase phase) {
        return stages.getOrDefault(phase, stages.get(BackupPhase.STAGING));
    }

    public Sound sound(String event) {
        return sounds.get(event);
    }

    public static final class Builder {
        private boolean enabled = true;
        private String audience = "ops";
        private String notifyPermission = "mcgit.notify";
        private int hideDelaySeconds = 5;
        private boolean animate = true;
        private final Map<BackupPhase, Stage> stages = new EnumMap<>(BackupPhase.class);
        private final Map<String, Sound> sounds = new java.util.LinkedHashMap<>();

        public Builder enabled(boolean v) { this.enabled = v; return this; }
        public Builder audience(String v) { this.audience = v; return this; }
        public Builder notifyPermission(String v) { this.notifyPermission = v; return this; }
        public Builder hideDelaySeconds(int v) { this.hideDelaySeconds = v; return this; }
        public Builder animate(boolean v) { this.animate = v; return this; }
        public Builder stage(BackupPhase p, Stage s) { this.stages.put(p, s); return this; }
        public Builder sound(String event, Sound s) { this.sounds.put(event, s); return this; }

        public BossBarConfig build() {
            // Fill any missing phases with sensible defaults.
            for (BackupPhase p : BackupPhase.values()) {
                stages.putIfAbsent(p, new Stage(p.name().toLowerCase().replace('_', ' '),
                        "BLUE", "SOLID"));
            }
            return new BossBarConfig(this);
        }
    }
}
