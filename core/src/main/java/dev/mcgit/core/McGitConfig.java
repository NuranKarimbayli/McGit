package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Immutable configuration model for McGit, populated from mcgit.yml.
 * All fields have safe defaults; see {@link #defaults()}.
 */
public final class McGitConfig {

    public enum SecretsMode {
        /** Redact values of secret-looking keys in committed blobs. */
        STRICT,
        /** Commit file contents exactly as they exist on disk (private repos). */
        RAW
    }

    public final String repoUrl;
    public final String branch;
    /** UI locale — a {@code languages/<locale>.yml} file name without extension. */
    public final String language;

    public final String authorName;
    public final String authorEmail;
    public final String commitMessage;
    public final boolean autoPush;
    /** Run one final backup during plugin shutdown before the core closes. */
    public final boolean backupOnShutdown;
    public final String credentialUsername;
    /** How automatic backups are triggered. */
    public enum AutoBackupMode {
        /** Legacy fixed-period timer ({@code auto-backup-interval-minutes}). */
        INTERVAL,
        /** Fire after detected changes settle for {@code debounce-settle-minutes},
         *  with {@code auto-backup-interval-minutes} as the max-wait safety flush. */
        DEBOUNCED
    }

    /** Auto-backup scheduling mode. */
    public final AutoBackupMode autoBackupMode;
    /** Minutes between automatic backups / debounced max-wait; 0 disables scheduling. */
    public final int autoBackupIntervalMinutes;
    /** Debounced mode: quiet period after the last detected change (minutes). */
    public final int debounceSettleMinutes;
    /** Debounced mode: how often the worktree is polled for changes (minutes). */
    public final int debounceCheckMinutes;

    /** Periodic GitHub release check for newer McGit versions. */
    public final boolean updateCheckEnabled;
    /** Hours between update checks; 0 = startup check only. */
    public final int updateCheckIntervalHours;
    /** Broadcast the update notice to permitted online players when found. */
    public final boolean updateNotifyPlayers;
    /** Tell permitted players about a pending update when they join. */
    public final boolean updateNotifyOnJoin;

    /** Extra command aliases beyond {@code /mcgit} (e.g. {@code git}, {@code mg}). */
    public final List<String> commandAliases;

    /** Servers shown by {@code /mcgit dashboard}; the local node is always first. */
    public record DashboardNodeSpec(String name, String branch) {
    }

    /** Configured dashboard nodes (may be empty — local node still shows). */
    public final List<DashboardNodeSpec> dashboardNodes;

    /**
     * Cross-server coordination over a shared MySQL/MariaDB database.
     * Phase 1 is read-only: nodes heartbeat into {@code mcgit_nodes} and
     * {@code /mcgit network} reports live status. Disabled by default;
     * when enabled the JDBC URL/user/password come from mcgit.yml or
     * secrets.local.yml ({@code ${ENV_VAR}} references are resolved).
     */
    public final boolean networkEnabled;
    public final String networkJdbcUrl;
    public final String networkUsername;
    public final String networkPassword;
    /** Registry identity; blank derives from the last {@code repo.branch} segment. */
    public final String networkNodeName;
    /** Seconds between heartbeat upserts (clamped >= 1). */
    public final int networkHeartbeatSeconds;
    /** Seconds without a heartbeat before a node shows offline (clamped >= 5). */
    public final int networkStaleSeconds;
    /** Seconds a queued task may wait before expiring (Phase 2, default 900). */
    public final int networkTaskTtlSeconds;

    /** Play a sound when a player enters an unknown/invalid subcommand. */
    public final boolean errorSoundEnabled;
    /** Bukkit {@code Sound} enum name (normalized: upper snake_case). */
    public final String errorSound;
    public final float errorSoundVolume;
    public final float errorSoundPitch;

    public final SecretsMode secretsMode;
    /** Extra regex fragments matched against config keys, in addition to built-ins. */
    public final List<String> extraSecretKeyPatterns;

    public final boolean trackWorlds;
    public final boolean trackPluginJars;
    public final List<String> extraIgnorePatterns;

    public final String tokenEnvVar;
    public final String tokenFile;

    /**
     * Max {@code backups/restore-*} directories kept after each restore;
     * oldest are pruned. 0 disables pruning.
     */
    public final int restoreMaxDirs;

    private McGitConfig(Builder b) {
        this.repoUrl = b.repoUrl;
        this.branch = b.branch;
        this.language = b.language;
        this.authorName = b.authorName;
        this.authorEmail = b.authorEmail;
        this.commitMessage = b.commitMessage;
        this.autoPush = b.autoPush;
        this.backupOnShutdown = b.backupOnShutdown;
        this.credentialUsername = b.credentialUsername;
        this.autoBackupMode = b.autoBackupMode;
        this.autoBackupIntervalMinutes = b.autoBackupIntervalMinutes;
        this.debounceSettleMinutes = b.debounceSettleMinutes;
        this.debounceCheckMinutes = b.debounceCheckMinutes;
        this.updateCheckEnabled = b.updateCheckEnabled;
        this.updateCheckIntervalHours = b.updateCheckIntervalHours;
        this.updateNotifyPlayers = b.updateNotifyPlayers;
        this.updateNotifyOnJoin = b.updateNotifyOnJoin;
        this.commandAliases = List.copyOf(b.commandAliases);
        this.dashboardNodes = List.copyOf(b.dashboardNodes);
        this.networkEnabled = b.networkEnabled;
        this.networkJdbcUrl = b.networkJdbcUrl;
        this.networkUsername = b.networkUsername;
        this.networkPassword = b.networkPassword;
        this.networkNodeName = b.networkNodeName;
        this.networkHeartbeatSeconds = b.networkHeartbeatSeconds;
        this.networkStaleSeconds = b.networkStaleSeconds;
        this.networkTaskTtlSeconds = b.networkTaskTtlSeconds;
        this.errorSoundEnabled = b.errorSoundEnabled;
        this.errorSound = b.errorSound;
        this.errorSoundVolume = b.errorSoundVolume;
        this.errorSoundPitch = b.errorSoundPitch;
        this.secretsMode = b.secretsMode;
        this.extraSecretKeyPatterns = List.copyOf(b.extraSecretKeyPatterns);
        this.trackWorlds = b.trackWorlds;
        this.trackPluginJars = b.trackPluginJars;
        this.extraIgnorePatterns = List.copyOf(b.extraIgnorePatterns);
        this.tokenEnvVar = b.tokenEnvVar;
        this.tokenFile = b.tokenFile;
        this.restoreMaxDirs = b.restoreMaxDirs;
    }

    public static McGitConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean hasRepoUrl() {
        return repoUrl != null && !repoUrl.isBlank();
    }

    public static final class Builder {
        private String repoUrl = "";
        private String branch = "servers/default";
        private String language = "en_us";
        private String authorName = "McGit";
        private String authorEmail = "mcgit@localhost";
        private String commitMessage = "mcgit backup {timestamp}";
        private boolean autoPush = true;
        private boolean backupOnShutdown = true;
        private String credentialUsername = "x-access-token";
        private AutoBackupMode autoBackupMode = AutoBackupMode.DEBOUNCED;
        private int autoBackupIntervalMinutes = 0;
        private int debounceSettleMinutes = 15;
        private int debounceCheckMinutes = 5;
        private boolean updateCheckEnabled = true;
        private int updateCheckIntervalHours = 24;
        private boolean updateNotifyPlayers = true;
        private boolean updateNotifyOnJoin = true;
        private final List<String> commandAliases = new ArrayList<>(List.of("git", "mg"));
        private final List<DashboardNodeSpec> dashboardNodes = new ArrayList<>();
        private boolean networkEnabled = false;
        private String networkJdbcUrl = "";
        private String networkUsername = "";
        private String networkPassword = "";
        private String networkNodeName = "";
        private int networkHeartbeatSeconds = 5;
        private int networkStaleSeconds = 30;
        private int networkTaskTtlSeconds = 900;
        private boolean errorSoundEnabled = true;
        private String errorSound = "ENTITY_VILLAGER_NO";
        private float errorSoundVolume = 1.0f;
        private float errorSoundPitch = 1.0f;
        private SecretsMode secretsMode = SecretsMode.STRICT;
        private final List<String> extraSecretKeyPatterns = new ArrayList<>();
        private boolean trackWorlds = false;
        private boolean trackPluginJars = false;
        private final List<String> extraIgnorePatterns = new ArrayList<>();
        private String tokenEnvVar = "MCGIT_GITHUB_TOKEN";
        private String tokenFile = "token.local";
        private int restoreMaxDirs = 10;

        public Builder repoUrl(String v) { this.repoUrl = v; return this; }
        public Builder branch(String v) { this.branch = v; return this; }
        public Builder language(String v) { this.language = v; return this; }
        public Builder authorName(String v) { this.authorName = v; return this; }
        public Builder authorEmail(String v) { this.authorEmail = v; return this; }
        public Builder commitMessage(String v) { this.commitMessage = v; return this; }
        public Builder autoPush(boolean v) { this.autoPush = v; return this; }
        public Builder backupOnShutdown(boolean v) { this.backupOnShutdown = v; return this; }
        public Builder credentialUsername(String v) { this.credentialUsername = v; return this; }
        public Builder autoBackupMode(AutoBackupMode v) { this.autoBackupMode = v; return this; }
        public Builder autoBackupIntervalMinutes(int v) { this.autoBackupIntervalMinutes = v; return this; }
        public Builder debounceSettleMinutes(int v) { this.debounceSettleMinutes = v; return this; }
        public Builder debounceCheckMinutes(int v) { this.debounceCheckMinutes = v; return this; }
        public Builder updateCheckEnabled(boolean v) { this.updateCheckEnabled = v; return this; }
        public Builder updateCheckIntervalHours(int v) { this.updateCheckIntervalHours = v; return this; }
        public Builder updateNotifyPlayers(boolean v) { this.updateNotifyPlayers = v; return this; }
        public Builder updateNotifyOnJoin(boolean v) { this.updateNotifyOnJoin = v; return this; }
        /** Replaces the alias list (used when mcgit.yml explicitly sets aliases). */
        public Builder commandAliases(List<String> aliases) {
            commandAliases.clear();
            if (aliases != null) {
                for (String a : aliases) {
                    addCommandAlias(a);
                }
            }
            return this;
        }
        /** Adds an alias; sanitized via {@link #sanitizeAlias}. */
        public Builder addCommandAlias(String v) {
            String a = sanitizeAlias(v);
            if (a != null && !commandAliases.contains(a)) {
                commandAliases.add(a);
            }
            return this;
        }
        /** Adds a dashboard node; blank names/branches are rejected. */
        public Builder addDashboardNode(String name, String branch) {
            if (name != null && branch != null
                    && !name.isBlank() && !branch.isBlank()) {
                dashboardNodes.add(new DashboardNodeSpec(name.trim(), branch.trim()));
            }
            return this;
        }
        public Builder networkEnabled(boolean v) { this.networkEnabled = v; return this; }
        public Builder networkJdbcUrl(String v) { this.networkJdbcUrl = v; return this; }
        public Builder networkUsername(String v) { this.networkUsername = v; return this; }
        public Builder networkPassword(String v) { this.networkPassword = v; return this; }
        public Builder networkNodeName(String v) { this.networkNodeName = v; return this; }
        public Builder networkHeartbeatSeconds(int v) { this.networkHeartbeatSeconds = v; return this; }
        public Builder networkStaleSeconds(int v) { this.networkStaleSeconds = v; return this; }
        public Builder networkTaskTtlSeconds(int v) { this.networkTaskTtlSeconds = v; return this; }
        public Builder errorSoundEnabled(boolean v) { this.errorSoundEnabled = v; return this; }
        public Builder errorSound(String v) { this.errorSound = v; return this; }
        public Builder errorSoundVolume(float v) { this.errorSoundVolume = v; return this; }
        public Builder errorSoundPitch(float v) { this.errorSoundPitch = v; return this; }
        public Builder secretsMode(SecretsMode v) { this.secretsMode = v; return this; }
        public Builder addSecretKeyPattern(String v) { this.extraSecretKeyPatterns.add(v); return this; }
        public Builder trackWorlds(boolean v) { this.trackWorlds = v; return this; }
        public Builder trackPluginJars(boolean v) { this.trackPluginJars = v; return this; }
        public Builder addIgnorePattern(String v) { this.extraIgnorePatterns.add(v); return this; }
        public Builder tokenEnvVar(String v) { this.tokenEnvVar = v; return this; }
        public Builder tokenFile(String v) { this.tokenFile = v; return this; }
        public Builder restoreMaxDirs(int v) { this.restoreMaxDirs = v; return this; }

        public McGitConfig build() { return new McGitConfig(this); }

        /**
         * Normalizes a raw alias: lowercase, {@code [a-z0-9_-]} only, 1–16
         * chars, never {@code mcgit} itself. Returns null when unusable.
         */
        static String sanitizeAlias(String raw) {
            if (raw == null) {
                return null;
            }
            String a = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (a.isEmpty() || a.length() > 16 || a.equals("mcgit")) {
                return null;
            }
            for (int i = 0; i < a.length(); i++) {
                char c = a.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                        || c == '_' || c == '-';
                if (!ok) {
                    return null;
                }
            }
            return a;
        }
    }
}
