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
    /** Minutes between automatic backups; 0 disables scheduling. */
    public final int autoBackupIntervalMinutes;

    /** Periodic GitHub release check for newer McGit versions. */
    public final boolean updateCheckEnabled;
    /** Hours between update checks; 0 = startup check only. */
    public final int updateCheckIntervalHours;
    /** Broadcast the update notice to permitted online players when found. */
    public final boolean updateNotifyPlayers;
    /** Tell permitted players about a pending update when they join. */
    public final boolean updateNotifyOnJoin;

    public final SecretsMode secretsMode;
    /** Extra regex fragments matched against config keys, in addition to built-ins. */
    public final List<String> extraSecretKeyPatterns;

    public final boolean trackWorlds;
    public final boolean trackPluginJars;
    public final List<String> extraIgnorePatterns;

    public final String tokenEnvVar;
    public final String tokenFile;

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
        this.autoBackupIntervalMinutes = b.autoBackupIntervalMinutes;
        this.updateCheckEnabled = b.updateCheckEnabled;
        this.updateCheckIntervalHours = b.updateCheckIntervalHours;
        this.updateNotifyPlayers = b.updateNotifyPlayers;
        this.updateNotifyOnJoin = b.updateNotifyOnJoin;
        this.secretsMode = b.secretsMode;
        this.extraSecretKeyPatterns = List.copyOf(b.extraSecretKeyPatterns);
        this.trackWorlds = b.trackWorlds;
        this.trackPluginJars = b.trackPluginJars;
        this.extraIgnorePatterns = List.copyOf(b.extraIgnorePatterns);
        this.tokenEnvVar = b.tokenEnvVar;
        this.tokenFile = b.tokenFile;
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
        private int autoBackupIntervalMinutes = 0;
        private boolean updateCheckEnabled = true;
        private int updateCheckIntervalHours = 24;
        private boolean updateNotifyPlayers = true;
        private boolean updateNotifyOnJoin = true;
        private SecretsMode secretsMode = SecretsMode.STRICT;
        private final List<String> extraSecretKeyPatterns = new ArrayList<>();
        private boolean trackWorlds = false;
        private boolean trackPluginJars = false;
        private final List<String> extraIgnorePatterns = new ArrayList<>();
        private String tokenEnvVar = "MCGIT_GITHUB_TOKEN";
        private String tokenFile = "token.local";

        public Builder repoUrl(String v) { this.repoUrl = v; return this; }
        public Builder branch(String v) { this.branch = v; return this; }
        public Builder language(String v) { this.language = v; return this; }
        public Builder authorName(String v) { this.authorName = v; return this; }
        public Builder authorEmail(String v) { this.authorEmail = v; return this; }
        public Builder commitMessage(String v) { this.commitMessage = v; return this; }
        public Builder autoPush(boolean v) { this.autoPush = v; return this; }
        public Builder backupOnShutdown(boolean v) { this.backupOnShutdown = v; return this; }
        public Builder credentialUsername(String v) { this.credentialUsername = v; return this; }
        public Builder autoBackupIntervalMinutes(int v) { this.autoBackupIntervalMinutes = v; return this; }
        public Builder updateCheckEnabled(boolean v) { this.updateCheckEnabled = v; return this; }
        public Builder updateCheckIntervalHours(int v) { this.updateCheckIntervalHours = v; return this; }
        public Builder updateNotifyPlayers(boolean v) { this.updateNotifyPlayers = v; return this; }
        public Builder updateNotifyOnJoin(boolean v) { this.updateNotifyOnJoin = v; return this; }
        public Builder secretsMode(SecretsMode v) { this.secretsMode = v; return this; }
        public Builder addSecretKeyPattern(String v) { this.extraSecretKeyPatterns.add(v); return this; }
        public Builder trackWorlds(boolean v) { this.trackWorlds = v; return this; }
        public Builder trackPluginJars(boolean v) { this.trackPluginJars = v; return this; }
        public Builder addIgnorePattern(String v) { this.extraIgnorePatterns.add(v); return this; }
        public Builder tokenEnvVar(String v) { this.tokenEnvVar = v; return this; }
        public Builder tokenFile(String v) { this.tokenFile = v; return this; }

        public McGitConfig build() { return new McGitConfig(this); }
    }
}
