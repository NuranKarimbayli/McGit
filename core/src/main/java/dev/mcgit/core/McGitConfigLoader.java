package dev.mcgit.core;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads mcgit.yml into {@link McGitConfig} and writes a commented default
 * config on first run. Tolerant of missing sections and wrong types.
 */
public final class McGitConfigLoader {

    private McGitConfigLoader() {
    }

    /**
     * Loads {@code mcgit.yml} (creating it on first run), then deep-merges the
     * optional sibling {@code secrets.local.yml} over it — the local file wins
     * on every key it sets, which is the supported way to keep tokens and
     * other machine-local values out of the committed config. Both files are
     * plain mcgit.yml-format YAML; lists replace wholesale (no element merge).
     *
     * @return the loaded config, whether mcgit.yml had to be created, and
     *         whether secrets.local.yml contributed overrides.
     */
    public static LoadResult loadOrCreate(Path configFile) throws IOException {
        if (Files.notExists(configFile)) {
            Files.createDirectories(configFile.getParent());
            writeDefault(configFile);
            return new LoadResult(McGitConfig.defaults(), true, false, List.of());
        }
        Map<String, Object> root;
        try (InputStream in = Files.newInputStream(configFile)) {
            Object raw;
            try {
                raw = new Yaml().load(in);
            } catch (RuntimeException e) {
                throw new IOException("Invalid mcgit.yml — fix the YAML syntax: "
                        + e.getMessage(), e);
            }
            root = raw instanceof Map ? new LinkedHashMap<>(castMap(raw))
                    : new LinkedHashMap<>();
        }

        Path localFile = configFile.resolveSibling("secrets.local.yml");
        boolean localApplied = false;
        if (Files.exists(localFile)) {
            Map<String, Object> local;
            try (InputStream in = Files.newInputStream(localFile)) {
                Object raw;
                try {
                    raw = new Yaml().load(in);
                } catch (RuntimeException e) {
                    throw new IOException("Invalid secrets.local.yml — fix the YAML syntax: "
                            + e.getMessage(), e);
                }
                local = raw instanceof Map ? castMap(raw) : Map.of();
            }
            deepMerge(root, local);
            localApplied = true;
        }
        List<McGitCore.ConfigWarning> warnings = new ArrayList<>();
        return new LoadResult(parse(root, warnings), false, localApplied, warnings);
    }

    /**
     * Recursively merges {@code over} into {@code base}: nested maps merge
     * key-by-key, every other value (scalars, lists) replaces outright.
     */
    @SuppressWarnings("unchecked")
    private static void deepMerge(Map<String, Object> base, Map<String, Object> over) {
        for (Map.Entry<String, Object> e : over.entrySet()) {
            Object bv = base.get(e.getKey());
            if (bv instanceof Map && e.getValue() instanceof Map) {
                deepMerge((Map<String, Object>) bv, castMap(e.getValue()));
            } else {
                base.put(e.getKey(), e.getValue());
            }
        }
    }

    /**
     * Extracts the bundled {@code config.template.yml} reference next to
     * {@code mcgit.yml} on first run. Never overwrites — the file is
     * documentation the admin may edit or delete.
     */
    public static void ensureTemplate(Path configFile, McGitLogger log)
            throws IOException {
        Path target = configFile.resolveSibling("config.template.yml");
        if (Files.exists(target)) {
            return;
        }
        Files.createDirectories(target.getParent());
        try (InputStream in = McGitConfigLoader.class
                .getResourceAsStream("/config.template.yml")) {
            if (in == null) {
                return;
            }
            Files.copy(in, target);
            log.info("Created config.template.yml — a commented reference of every option.");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object raw) {
        return (Map<String, Object>) raw;
    }

    private static McGitConfig parse(Map<String, Object> root,
                                     List<McGitCore.ConfigWarning> warnings) {
        McGitConfig.Builder b = McGitConfig.builder();

        Map<String, Object> repo = section(root, "repo");
        b.repoUrl(str(repo, "url", ""));
        b.branch(str(repo, "branch", "servers/default"));
        b.language(str(root, "language", "en_us"));

        Map<String, Object> git = section(root, "git");
        b.authorName(str(git, "author-name", "McGit"));
        b.authorEmail(str(git, "author-email", "mcgit@localhost"));
        b.commitMessage(str(git, "commit-message", "mcgit backup {timestamp}"));
        b.autoPush(bool(git, "auto-push", true));
        b.backupOnShutdown(bool(git, "backup-on-shutdown", true));
        b.credentialUsername(str(git, "credential-username", "x-access-token"));
        String autoMode = str(git, "auto-backup-mode", "debounced").trim()
                .toLowerCase(java.util.Locale.ROOT);
        if (autoMode.equals("interval")) {
            b.autoBackupMode(McGitConfig.AutoBackupMode.INTERVAL);
        } else if (autoMode.equals("debounced")) {
            b.autoBackupMode(McGitConfig.AutoBackupMode.DEBOUNCED);
        } else {
            // Unknown value silently fell back to debounced before — surface it.
            warnings.add(new McGitCore.ConfigWarning("bad-auto-mode", autoMode,
                    "git.auto-backup-mode '" + autoMode + "' is not 'debounced'"
                            + " or 'interval' — using debounced"));
            b.autoBackupMode(McGitConfig.AutoBackupMode.DEBOUNCED);
        }
        // Clamp: negative values would crash platform schedulers at enable.
        b.autoBackupIntervalMinutes(Math.max(0, intVal(git, "auto-backup-interval-minutes", 0)));
        // Check cadence must stay >= 1 min — schedulers can't run faster.
        b.debounceSettleMinutes(Math.max(0, intVal(git, "debounce-settle-minutes", 15)));
        b.debounceCheckMinutes(Math.max(1, intVal(git, "debounce-check-minutes", 5)));

        Map<String, Object> update = section(root, "update-check");
        b.updateCheckEnabled(bool(update, "enabled", true));
        b.updateCheckIntervalHours(Math.max(0, intVal(update, "check-interval-hours", 24)));
        b.updateNotifyPlayers(bool(update, "notify-players", true));
        b.updateNotifyOnJoin(bool(update, "notify-on-join", true));

        Map<String, Object> commands = section(root, "commands");
        if (commands.containsKey("aliases")) {
            // Explicit list replaces the defaults (git, mg); [] disables all.
            List<String> aliases = new java.util.ArrayList<>();
            for (Object a : list(commands, "aliases")) {
                aliases.add(String.valueOf(a));
            }
            b.commandAliases(aliases);
        }

        Map<String, Object> errors = section(root, "errors");
        b.errorSoundEnabled(bool(errors, "sound-enabled", true));
        b.errorSound(normalizeSound(str(errors, "sound", "ENTITY_VILLAGER_NO")));
        b.errorSoundVolume((float) doubleVal(errors, "volume", 1.0));
        b.errorSoundPitch((float) doubleVal(errors, "pitch", 1.0));

        Map<String, Object> secrets = section(root, "secrets");
        String mode = str(secrets, "mode", "strict");
        try {
            b.secretsMode(McGitConfig.SecretsMode.valueOf(mode.trim().toUpperCase()));
        } catch (IllegalArgumentException e) {
            warnings.add(new McGitCore.ConfigWarning("bad-secrets-mode",
                    mode.trim(),
                    "secrets.mode '" + mode.trim() + "' is not 'strict' or 'raw'"
                            + " — using strict"));
            b.secretsMode(McGitConfig.SecretsMode.STRICT);
        }
        for (Object p : list(secrets, "extra-key-patterns")) {
            b.addSecretKeyPattern(String.valueOf(p));
        }

        Map<String, Object> ignore = section(root, "ignore");
        b.trackWorlds(bool(ignore, "track-worlds", false));
        b.trackPluginJars(bool(ignore, "track-plugin-jars", false));
        for (Object p : list(ignore, "extra-patterns")) {
            b.addIgnorePattern(String.valueOf(p));
        }

        Map<String, Object> dashboard = section(root, "dashboard");
        for (Object n : list(dashboard, "nodes")) {
            if (n instanceof Map<?, ?> m) {
                b.addDashboardNode(str(castMap(m), "name", ""),
                        str(castMap(m), "branch", ""));
            } else {
                // Plain "servers/lobby" string — display name = last segment.
                String branch = String.valueOf(n).trim();
                String name = branch.substring(branch.lastIndexOf('/') + 1);
                b.addDashboardNode(name, branch);
            }
        }

        Map<String, Object> network = section(root, "network");
        b.networkEnabled(bool(network, "enabled", false));
        b.networkJdbcUrl(envRef(str(network, "jdbc-url", "")));
        b.networkUsername(envRef(str(network, "username", "")));
        b.networkPassword(envRef(str(network, "password", "")));
        b.networkNodeName(str(network, "node-name", "").trim());
        // Heartbeat cadence floor of 1s; stale threshold floor of 5s so a
        // misconfigured value can't mark every node offline instantly.
        b.networkHeartbeatSeconds(Math.max(1, intVal(network, "heartbeat-seconds", 5)));
        b.networkStaleSeconds(Math.max(5, intVal(network, "stale-seconds", 30)));
        b.networkTaskTtlSeconds(Math.max(60,
                intVal(network, "task-ttl-seconds", 900)));

        Map<String, Object> token = section(root, "token");
        b.tokenEnvVar(str(token, "env-var", "MCGIT_GITHUB_TOKEN"));
        b.tokenFile(str(token, "file", "token.local"));

        Map<String, Object> restore = section(root, "restore");
        // Clamp: negative would delete every restore dir after each run.
        b.restoreMaxDirs(Math.max(0, intVal(restore, "max-dirs", 10)));

        return b.build();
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

    /** Matches a whole-string {@code ${ENV_VAR}} reference. */
    private static final java.util.regex.Pattern ENV_REF =
            java.util.regex.Pattern.compile("^\\$\\{([A-Za-z_][A-Za-z0-9_]*)}$");

    /**
     * Resolves a {@code ${ENV_VAR}} reference to the environment value;
     * literal strings pass through trimmed. Unset variables resolve to ""
     * (same contract as the Discord webhook URL resolver).
     */
    static String envRef(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        java.util.regex.Matcher m = ENV_REF.matcher(s);
        if (m.matches()) {
            String env = System.getenv(m.group(1));
            return env == null ? "" : env.trim();
        }
        return s;
    }

    private static List<?> list(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof List ? (List<?>) v : List.of();
    }

    private static double doubleVal(Map<String, Object> map, String key, double def) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    /** Uppercases and snake_cases a Bukkit Sound name; blank → default. */
    static String normalizeSound(String raw) {
        if (raw == null || raw.isBlank()) {
            return "ENTITY_VILLAGER_NO";
        }
        String s = raw.trim().toUpperCase(java.util.Locale.ROOT)
                .replace('-', '_').replace(' ', '_');
        return s.isEmpty() ? "ENTITY_VILLAGER_NO" : s;
    }

    /** Writes a commented default mcgit.yml. */
    public static void writeDefault(Path configFile) throws IOException {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String text = """
                # McGit configuration — generated %s
                # Documentation: each server pushes its own branch to a single repo.

                # UI language — a file name inside languages/ without the .yml
                # extension. Bundled: en_us, ru_ru, tr_tr, es_es. Add your own
                # <locale>.yml there and set it here, then /mcgit reload.
                language: "en_us"

                repo:
                  # GitHub HTTPS remote, e.g. https://github.com/you/mcgit-backups.git
                  url: ""
                  # Per-server branch, e.g. servers/lobby, servers/survival, servers/proxy
                  branch: "servers/default"

                git:
                  author-name: "McGit"
                  author-email: "mcgit@localhost"
                  # Commit message template. Placeholders (resolved at commit time):
                  #   {timestamp} {date} {time}  {branch}  {hostname} {server}
                  #   {worlds-count}  {platform}
                  # {worlds-count} is the loaded world count on Bukkit servers and "n/a"
                  # on proxies. /mcgit commit -m "msg" overrides the template entirely.
                  commit-message: "mcgit backup {timestamp}"
                  # Push to remote after each commit. Set false to only commit locally.
                  auto-push: true
                  # Run one final backup when the server shuts down (/stop, restart).
                  backup-on-shutdown: true
                  # Auto-backup mode:
                  #   debounced = wait until detected changes settle (default — avoids
                  #               empty commits and half-edited files)
                  #   interval  = legacy fixed-period timer (fires every interval below)
                  auto-backup-mode: "debounced"
                  # Interval mode: minutes between backups. Debounced mode: max-wait —
                  # a backup is forced at most this long after changes first appear.
                  # 0 disables automatic backups entirely.
                  auto-backup-interval-minutes: 0
                  # Debounced mode only: quiet period (minutes) after the last detected
                  # change before a backup fires.
                  debounce-settle-minutes: 15
                  # Debounced mode only: how often the worktree is polled for changes.
                  debounce-check-minutes: 5
                  # Username used with the token for HTTPS auth (any non-empty value works for PATs).
                  credential-username: "x-access-token"

                secrets:
                  # strict = redact values of secret-looking keys in the committed blobs.
                  # raw    = commit file contents verbatim (only for private repos you fully trust).
                  mode: strict
                  # Extra regex fragments matched against config keys, e.g. "discord\\\\.gg".
                  # These are regular expressions — keep them simple; a pathological
                  # pattern can stall the git thread during scrubbing.
                  extra-key-patterns: []

                ignore:
                  # Also commit world*/ directories (not recommended — huge and churn-heavy).
                  track-worlds: false
                  # Also commit plugin .jar binaries (off by default to keep repos lean).
                  track-plugin-jars: false
                  # Additional .gitignore patterns, e.g. "plugins/WorldEdit/history/"
                  extra-patterns: []

                token:
                  # Resolution order: env var first, then this file — checked in
                  # the plugin data dir (auto-created empty on first run), then
                  # the legacy server-root copy as a fallback. Gitignored.
                  env-var: "MCGIT_GITHUB_TOKEN"
                  file: "token.local"

                # restore:
                #   max-dirs: 10   # backups/restore-* dirs kept; oldest pruned (0 = keep all)

                commands:
                  # Extra aliases for /mcgit — /git and /mg work out of the box.
                  # Replace the whole list to customize ([] disables all aliases;
                  # /mcgit itself always works). Names: a-z 0-9 _ - (max 16 chars).
                  aliases: ["git", "mg"]

                errors:
                  # Play a sound when a player enters an unknown/invalid command.
                  # Bukkit/Paper only — proxies have no player sound API (no-op).
                  sound-enabled: true
                  # Bukkit Sound enum name (ENTITY_VILLAGER_NO, BLOCK_NOTE_BLOCK_BASS, ...).
                  sound: "ENTITY_VILLAGER_NO"
                  volume: 1.0
                  pitch: 1.0

                update-check:
                  # Periodically check GitHub Releases for a newer McGit and notify
                  # the console + permitted players (mcgit.update.notify / mcgit.admin).
                  enabled: true
                  # Hours between checks; 0 = check once at startup only.
                  check-interval-hours: 24
                  # Announce a detected update to permitted online players immediately.
                  notify-players: true
                  # Tell permitted players about a pending update when they join.
                  notify-on-join: true

                dashboard:
                  # Servers shown by /mcgit dashboard — one entry per backend node.
                  # Each node's tip is read from this repo's branches (the shared
                  # single-repo-per-network layout). The local server is always
                  # listed first; entries here add the other nodes.
                  # nodes:
                  #   - name: "lobby"
                  #     branch: "servers/lobby"
                  #   - name: "survival"
                  #     branch: "servers/survival"

                # network:
                #   Cross-server coordination over a shared MySQL/MariaDB database.
                #   Nodes heartbeat into mcgit_nodes and /mcgit network shows
                #   live status; Phase 2 adds /mcgit backup --node/--all task
                #   dispatch through the mcgit_tasks queue.
                #   Disabled by default — set enabled: true and a jdbc-url to activate.
                #   Put the password in secrets.local.yml or use "${ENV_VAR}" —
                #   never commit real credentials to mcgit.yml.
                #   enabled: false
                #   jdbc-url: "jdbc:mysql://dbhost:3306/mcgit?useSSL=false&allowPublicKeyRetrieval=true"
                #   username: "mcgit"
                #   password: "${MCGIT_DB_PASSWORD}"
                #   node-name: ""            # default: last segment of repo.branch
                #   heartbeat-seconds: 5     # upsert interval (min 1)
                #   stale-seconds: 30        # no heartbeat for this long = offline (min 5)
                #   task-ttl-seconds: 900    # queued task expiry (min 60)
                """.formatted(stamp);
        Files.writeString(configFile, text);
    }

    public record LoadResult(McGitConfig config, boolean created,
                             boolean localOverridesApplied,
                             List<McGitCore.ConfigWarning> warnings) {
    }
}
