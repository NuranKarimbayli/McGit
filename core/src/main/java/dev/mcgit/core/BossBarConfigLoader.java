package dev.mcgit.core;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Loads {@code bossbar.yml} into {@link BossBarConfig} and writes a commented
 * default on first run. Invalid colors/styles/audiences fall back to safe
 * defaults rather than failing — a typo in one line must never break backups.
 */
public final class BossBarConfigLoader {

    private static final Set<String> COLORS = Set.of(
            "BLUE", "GREEN", "RED", "YELLOW", "PINK", "PURPLE", "WHITE");
    private static final Set<String> STYLES = Set.of(
            "SOLID", "SEGMENTED_6", "SEGMENTED_10", "SEGMENTED_12", "SEGMENTED_20");
    private static final Set<String> AUDIENCES = Set.of("ops", "all", "permission");
    private static final Set<String> SOUND_EVENTS =
            Set.of("on-start", "on-push", "on-success", "on-error");

    private BossBarConfigLoader() {
    }

    public static BossBarConfig loadOrCreate(Path configFile) throws IOException {
        if (Files.notExists(configFile)) {
            Files.createDirectories(configFile.getParent());
            writeDefault(configFile);
            return BossBarConfig.defaults();
        }
        try (InputStream in = Files.newInputStream(configFile)) {
            Object raw;
            try {
                raw = new Yaml().load(in);
            } catch (RuntimeException e) {
                throw new IOException("Invalid bossbar.yml — fix the YAML syntax: "
                        + e.getMessage(), e);
            }
            return parse(raw instanceof Map ? castMap(raw) : Map.of());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object raw) {
        return (Map<String, Object>) raw;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> root, String key) {
        Object v = root.get(key);
        return v instanceof Map ? (Map<String, Object>) v : Map.of();
    }

    private static String str(Map<String, Object> map, String key, String def) {
        Object v = map.get(key);
        return v == null ? def : String.valueOf(v);
    }

    private static int intVal(Map<String, Object> map, String key, int def) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static float floatVal(Map<String, Object> map, String key, float def) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v instanceof String) {
            try {
                return Float.parseFloat(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static boolean bool(Map<String, Object> map, String key, boolean def) {
        Object v = map.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return def;
    }

    private static Map<String, Object> stageSection(Map<String, Object> root, String key) {
        return section(root, key);
    }

    private static BossBarConfig parse(Map<String, Object> root) {
        BossBarConfig.Builder b = BossBarConfig.builder();

        b.enabled(bool(root, "enabled", true));
        String audience = str(root, "audience", "ops").toLowerCase(Locale.ROOT);
        b.audience(AUDIENCES.contains(audience) ? audience : "ops");
        b.notifyPermission(str(root, "notify-permission", "mcgit.notify"));
        b.hideDelaySeconds(Math.max(1, intVal(root, "hide-delay-seconds", 5)));
        b.animate(bool(root, "animate", true));

        Map<String, Object> stages = section(root, "stages");
        for (BackupPhase phase : BackupPhase.values()) {
            String key = phase.name().toLowerCase(Locale.ROOT).replace('_', '-');
            Map<String, Object> s = stageSection(stages, key);
            if (s.isEmpty()) {
                continue; // builder fills defaults
            }
            String title = str(s, "title", phase.name().toLowerCase().replace('_', ' '));
            String color = str(s, "color", "BLUE").toUpperCase(Locale.ROOT);
            String style = str(s, "style", "SOLID").toUpperCase(Locale.ROOT);
            b.stage(phase, new BossBarConfig.Stage(
                    title,
                    COLORS.contains(color) ? color : "BLUE",
                    STYLES.contains(style) ? style : "SOLID"));
        }

        Map<String, Object> sounds = section(root, "sounds");
        for (String event : SOUND_EVENTS) {
            Map<String, Object> s = section(sounds, event);
            if (s.isEmpty()) {
                continue;
            }
            String name = str(s, "sound", "");
            b.sound(event, new BossBarConfig.Sound(
                    name,
                    Math.max(0f, Math.min(1f, floatVal(s, "volume", 1.0f))),
                    Math.max(0f, Math.min(2f, floatVal(s, "pitch", 1.0f)))));
        }

        return b.build();
    }

    /** Writes a commented default bossbar.yml. */
    public static void writeDefault(Path configFile) throws IOException {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String text = """
                # McGit BossBar progress — generated %s
                # Shown to players during /mcgit backup and scheduled backups.
                # Placeholders: {stage} {progress} {branch} {commit} {elapsed} {duration}

                enabled: true

                # Who sees the bar: ops | all | permission
                audience: ops
                # Only used when audience: permission
                notify-permission: "mcgit.notify"

                # Seconds the finished (green/red) bar stays before hiding.
                hide-delay-seconds: 5
                # Smoothly animate progress toward each stage instead of jumping.
                animate: true

                stages:
                  # Keys map to BackupPhase; colors: BLUE GREEN RED YELLOW PINK PURPLE WHITE
                  # styles: SOLID SEGMENTED_6 SEGMENTED_10 SEGMENTED_12 SEGMENTED_20
                  saving-worlds:
                    title: "&bMcGit &7— &fSaving worlds…  &8{elapsed}s"
                    color: "YELLOW"
                    style: "SEGMENTED_10"
                  staging:
                    title: "&bMcGit &7— &fStaging & scrubbing…  &8{elapsed}s"
                    color: "BLUE"
                    style: "SEGMENTED_10"
                  committing:
                    title: "&bMcGit &7— &fCommitting…  &8{elapsed}s"
                    color: "BLUE"
                    style: "SEGMENTED_10"
                  pushing:
                    title: "&bMcGit &7— &fPushing to GitHub…  &8{elapsed}s"
                    color: "PURPLE"
                    style: "SEGMENTED_10"
                  completed:
                    title: "&bMcGit &7— &aBackup complete &8({commit})&7 — &f{branch}"
                    color: "GREEN"
                    style: "SOLID"
                  failed:
                    title: "&bMcGit &7— &cBackup failed &8— &f{stage}"
                    color: "RED"
                    style: "SOLID"

                # Sound names are Bukkit Sound enum names (e.g. BLOCK_NOTE_BLOCK_PLING).
                # Invalid/empty names are silently ignored. volume 0-1, pitch 0-2.
                sounds:
                  on-start:
                    sound: "BLOCK_NOTE_BLOCK_PLING"
                    volume: 0.6
                    pitch: 1.2
                  on-push:
                    sound: "BLOCK_NOTE_BLOCK_BIT"
                    volume: 0.5
                    pitch: 1.4
                  on-success:
                    sound: "ENTITY_PLAYER_LEVELUP"
                    volume: 0.7
                    pitch: 1.0
                  on-error:
                    sound: "ENTITY_VILLAGER_NO"
                    volume: 0.8
                    pitch: 0.8
                """.formatted(stamp);
        Files.writeString(configFile, text);
    }
}
