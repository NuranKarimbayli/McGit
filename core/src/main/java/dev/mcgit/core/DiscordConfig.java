package dev.mcgit.core;

import java.util.List;

/**
 * Immutable model for {@code discord.yml} — Discord webhook notifications.
 * Platform-agnostic: stores templates as strings; {@link DiscordNotifier}
 * renders placeholders and builds the JSON payload.
 */
public final class DiscordConfig {

    /** One embed field ({@code name}/{@code value}/{@code inline}). */
    public record EmbedField(String name, String value, boolean inline) {
    }

    /**
     * One embed template. {@code color} is the parsed Discord color int
     * (0xRRGGBB); invalid config values fall back to the embed's default.
     */
    public record Embed(String title, String description, int color,
                        String thumbnailUrl, String footerText, String footerIconUrl,
                        boolean timestamp, List<EmbedField> fields) {
    }

    public final boolean enabled;
    /** Raw webhook URL — may be a literal https URL or {@code ${ENV_VAR}}. */
    public final String webhookUrl;
    public final String username;
    public final String avatarUrl;
    public final boolean notifyOnSuccess;
    public final boolean notifyOnFailure;
    public final boolean notifyOnNoChanges;
    public final boolean notifyOnShutdownBackup;
    /** Optional Discord mention prepended on failure (e.g. {@code "<@&123>"}). */
    public final String failureMention;
    public final Embed success;
    public final Embed failure;
    public final Embed noChanges;

    private DiscordConfig(Builder b) {
        this.enabled = b.enabled;
        this.webhookUrl = b.webhookUrl;
        this.username = b.username;
        this.avatarUrl = b.avatarUrl;
        this.notifyOnSuccess = b.notifyOnSuccess;
        this.notifyOnFailure = b.notifyOnFailure;
        this.notifyOnNoChanges = b.notifyOnNoChanges;
        this.notifyOnShutdownBackup = b.notifyOnShutdownBackup;
        this.failureMention = b.failureMention;
        this.success = b.success;
        this.failure = b.failure;
        this.noChanges = b.noChanges;
    }

    public static DiscordConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private boolean enabled = false;
        private String webhookUrl = "";
        private String username = "McGit";
        private String avatarUrl = "";
        private boolean notifyOnSuccess = true;
        private boolean notifyOnFailure = true;
        private boolean notifyOnNoChanges = false;
        private boolean notifyOnShutdownBackup = true;
        private String failureMention = "";
        private Embed success = defaultSuccess();
        private Embed failure = defaultFailure();
        private Embed noChanges = defaultNoChanges();

        public Builder enabled(boolean v) { this.enabled = v; return this; }
        public Builder webhookUrl(String v) { this.webhookUrl = v; return this; }
        public Builder username(String v) { this.username = v; return this; }
        public Builder avatarUrl(String v) { this.avatarUrl = v; return this; }
        public Builder notifyOnSuccess(boolean v) { this.notifyOnSuccess = v; return this; }
        public Builder notifyOnFailure(boolean v) { this.notifyOnFailure = v; return this; }
        public Builder notifyOnNoChanges(boolean v) { this.notifyOnNoChanges = v; return this; }
        public Builder notifyOnShutdownBackup(boolean v) { this.notifyOnShutdownBackup = v; return this; }
        public Builder failureMention(String v) { this.failureMention = v; return this; }
        public Builder success(Embed v) { this.success = v; return this; }
        public Builder failure(Embed v) { this.failure = v; return this; }
        public Builder noChanges(Embed v) { this.noChanges = v; return this; }

        public DiscordConfig build() {
            return new DiscordConfig(this);
        }

        private static Embed defaultSuccess() {
            return new Embed(
                    "✅ Backup complete — {server}",
                    "**{files-changed}** file(s) changed on `{branch}` by {trigger} backup.",
                    0x2ECC71,
                    "",
                    "McGit • {short-commit}",
                    "",
                    true,
                    List.of(
                            new EmbedField("Commit", "`{commit}`", true),
                            new EmbedField("Pushed", "{pushed}", true),
                            new EmbedField("Changes", "+{insertions} / -{deletions}", true),
                            new EmbedField("Duration", "{duration}", true)));
        }

        private static Embed defaultFailure() {
            return new Embed(
                    "❌ Backup failed — {server}",
                    "{error}",
                    0xE74C3C,
                    "",
                    "McGit • {platform}",
                    "",
                    true,
                    List.of(
                            new EmbedField("Branch", "`{branch}`", true),
                            new EmbedField("Trigger", "{trigger}", true),
                            new EmbedField("Duration", "{duration}", true)));
        }

        private static Embed defaultNoChanges() {
            return new Embed(
                    "ℹ️ Nothing to commit — {server}",
                    "Worktree is clean; no backup was needed.",
                    0x95A5A6,
                    "",
                    "McGit • {branch}",
                    "",
                    true,
                    List.of());
        }
    }
}
