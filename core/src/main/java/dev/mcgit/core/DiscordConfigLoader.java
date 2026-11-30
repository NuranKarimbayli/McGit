package dev.mcgit.core;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Loads {@code discord.yml} into {@link DiscordConfig} and writes a commented
 * default on first run. Invalid values fall back to safe defaults — a typo
 * must never break backups or notifications.
 */
public final class DiscordConfigLoader {

    private DiscordConfigLoader() {
    }

    public static DiscordConfig loadOrCreate(Path configFile) throws IOException {
        if (Files.notExists(configFile)) {
            Files.createDirectories(configFile.getParent());
            writeDefault(configFile);
            return DiscordConfig.defaults();
        }
        try (InputStream in = Files.newInputStream(configFile)) {
            Object raw;
            try {
                raw = new Yaml().load(in);
            } catch (RuntimeException e) {
                throw new IOException("Invalid discord.yml — fix the YAML syntax: "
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

    private static boolean bool(Map<String, Object> map, String key, boolean def) {
        Object v = map.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return def;
    }

    /** Parses "#RRGGBB" / "#RGB" / decimal into a Discord color int, else def. */
    static int parseColor(Object raw, int def) {
        if (raw == null) {
            return def;
        }
        String s = String.valueOf(raw).trim();
        try {
            if (s.startsWith("#")) {
                String hex = s.substring(1);
                if (hex.length() == 3) {
                    hex = "" + hex.charAt(0) + hex.charAt(0)
                            + hex.charAt(1) + hex.charAt(1)
                            + hex.charAt(2) + hex.charAt(2);
                }
                if (hex.length() == 6) {
                    return Integer.parseInt(hex, 16);
                }
                return def;
            }
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static DiscordConfig.Embed parseEmbed(Map<String, Object> root, String key,
                                                  DiscordConfig.Embed def) {
        Map<String, Object> m = section(root, key);
        if (m.isEmpty()) {
            return def;
        }
        List<DiscordConfig.EmbedField> fields = new ArrayList<>();
        Object rawFields = m.get("fields");
        if (rawFields instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> fm) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> f = (Map<String, Object>) fm;
                    fields.add(new DiscordConfig.EmbedField(
                            str(f, "name", ""),
                            str(f, "value", ""),
                            bool(f, "inline", false)));
                }
            }
        }
        return new DiscordConfig.Embed(
                str(m, "title", def.title()),
                str(m, "description", def.description()),
                parseColor(m.get("color"), def.color()),
                str(m, "thumbnail-url", def.thumbnailUrl()),
                str(m, "footer-text", def.footerText()),
                str(m, "footer-icon-url", def.footerIconUrl()),
                bool(m, "timestamp", def.timestamp()),
                List.copyOf(fields));
    }

    private static DiscordConfig parse(Map<String, Object> root) {
        DiscordConfig.Builder b = DiscordConfig.builder();
        b.enabled(bool(root, "enabled", false));
        b.webhookUrl(str(root, "webhook-url", "").trim());
        b.username(str(root, "username", "McGit"));
        b.avatarUrl(str(root, "avatar-url", ""));
        b.notifyOnSuccess(bool(root, "notify-on-success", true));
        b.notifyOnFailure(bool(root, "notify-on-failure", true));
        b.notifyOnNoChanges(bool(root, "notify-on-no-changes", false));
        b.notifyOnShutdownBackup(bool(root, "notify-on-shutdown-backup", true));
        b.failureMention(str(root, "failure-mention", ""));

        DiscordConfig def = DiscordConfig.defaults();
        b.success(parseEmbed(root, "success", def.success));
        b.failure(parseEmbed(root, "failure", def.failure));
        b.noChanges(parseEmbed(root, "no-changes", def.noChanges));
        return b.build();
    }

    /** Writes a commented default discord.yml. */
    public static void writeDefault(Path configFile) throws IOException {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String text = """
                # McGit Discord notifications — generated %s
                # Set enabled: true and a valid webhook-url to activate.
                # Placeholders: {server} {platform} {branch} {commit} {short-commit}
                #   {files-changed} {insertions} {deletions} {pushed} {duration}
                #   {trigger} {error} {timestamp}

                enabled: false

                # Discord webhook URL. Literal https://discord.com/api/webhooks/... URL,
                # or an env-var reference like "${MCGIT_DISCORD_WEBHOOK}".
                # Leave empty to disable notifications silently.
                webhook-url: ""

                # Optional sender overrides shown in Discord.
                username: "McGit"
                avatar-url: ""

                # Which backup outcomes send a message.
                notify-on-success: true
                notify-on-failure: true
                notify-on-no-changes: false
                # Set false to skip notifications for the shutdown backup.
                notify-on-shutdown-backup: true

                # Optional mention prepended to failure messages, e.g. "<@&123456789>"
                # (role) or "<@123456789>" (user). Leave empty for none.
                failure-mention: ""

                # Embed templates. color: "#RRGGBB" hex or decimal int.
                # thumbnail-url / footer-icon-url: optional image URLs.
                # timestamp: true adds the current time footer.
                success:
                  title: "Backup complete — {server}"
                  description: "**{files-changed}** file(s) changed on `{branch}`."
                  color: "#2ECC71"
                  thumbnail-url: ""
                  footer-text: "McGit • {short-commit}"
                  footer-icon-url: ""
                  timestamp: true
                  fields:
                    - name: "Commit"
                      value: "`{commit}`"
                      inline: true
                    - name: "Pushed"
                      value: "{pushed}"
                      inline: true
                    - name: "Changes"
                      value: "+{insertions} / -{deletions}"
                      inline: true
                    - name: "Duration"
                      value: "{duration}"
                      inline: true

                failure:
                  title: "Backup failed — {server}"
                  description: "{error}"
                  color: "#E74C3C"
                  thumbnail-url: ""
                  footer-text: "McGit • {platform}"
                  footer-icon-url: ""
                  timestamp: true
                  fields:
                    - name: "Branch"
                      value: "`{branch}`"
                      inline: true
                    - name: "Trigger"
                      value: "{trigger}"
                      inline: true
                    - name: "Duration"
                      value: "{duration}"
                      inline: true

                no-changes:
                  title: "Nothing to commit — {server}"
                  description: "Worktree is clean; no backup was needed."
                  color: "#95A5A6"
                  thumbnail-url: ""
                  footer-text: "McGit • {branch}"
                  footer-icon-url: ""
                  timestamp: true
                  fields: []
                """.formatted(stamp);
        Files.writeString(configFile, text);
    }
}
