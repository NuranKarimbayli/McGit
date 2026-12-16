package dev.mcgit.velocity;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import dev.mcgit.core.BackupResult;
import dev.mcgit.core.BackupTrigger;
import dev.mcgit.core.CommitInfo;
import dev.mcgit.core.ConfigWarnings;
import dev.mcgit.core.DoctorFormatter;
import dev.mcgit.core.DryRunFormatter;
import dev.mcgit.core.CommandHelp;
import dev.mcgit.core.DashboardFormatter;
import dev.mcgit.core.CommandRouter;
import dev.mcgit.core.GitService;
import dev.mcgit.core.IgnoresFormatter;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.Messages;
import dev.mcgit.core.NetworkFormatter;
import dev.mcgit.core.RepoInfo;
import dev.mcgit.core.StatusFormatter;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * {@code /mcgit <backup|status|last|reload>} for Velocity.
 *
 * Velocity executes commands off the tick loop and CommandSource is
 * thread-safe, so git callbacks can reply directly — no scheduler hop needed
 * (unlike the Bukkit adapter).
 *
 * <p>All user-facing text comes from {@code languages/<locale>.yml} via
 * {@link Messages}; {@code &} color codes are rendered through Adventure's
 * {@link LegacyComponentSerializer}.
 */
final class McGitVelocityCommand implements SimpleCommand {

    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.legacyAmpersand();

    private final McGitVelocityPlugin plugin;

    McGitVelocityCommand(McGitVelocityPlugin plugin) {
        this.plugin = plugin;
    }

    private Messages m() {
        return plugin.messages();
    }

    /** Sends a legacy {@code &}-coded message (prefix included). */
    static void tell(CommandSource source, String message) {
        source.sendMessage(LEGACY.deserialize(McGitVelocityPlugin.PREFIX + message));
    }

    @Override
    public void execute(@NotNull Invocation invocation) {
        CommandSource source = invocation.source();
        McGitCore core = plugin.core();
        if (core == null || !core.isStarted()) {
            tell(source, m().t("command.not-running"));
            return;
        }

        String[] args = invocation.arguments();
        CommandRouter.Route route = CommandRouter.parse(args);

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        // route.sub() is the canonical name ("tag"/"restore" even under tree).
        String node = McGitPermissions.requiredNode(route.sub());
        if (node != null && !hasPermission(source, node)) {
            tell(source, m().t("command.no-permission", "node", node));
            return;
        }

        switch (route.action()) {
            case HELP -> CommandHelp.lines(m()).forEach(line -> tell(source, line));
            case BACKUP -> {
                if (route.remote() != null) {
                    remoteBackup(source, route);
                } else {
                    startBackup(source, null, route.arg(), route.dryRun());
                }
            }
            case BACKUP_USAGE -> tell(source, route.dryRun()
                    ? m().t("command.dry-run-remote")
                    : m().t("command.backup-usage"));
            case COMMIT -> startBackup(source, route.message(), null, route.dryRun());
            case COMMIT_USAGE -> tell(source, m().t("command.commit-usage"));
            case STATUS -> core.status().thenAccept(info -> tell(source, describe(info, m())));
            case DIFF -> core.diff().thenAccept(diffs -> tell(source, describeDiff(diffs, m())));
            case IGNORES -> core.ignores(route.arg()).thenAccept(report -> tell(source,
                    String.join("\n", IgnoresFormatter.lines(report, route.arg(), m()))));
            case DOCTOR -> core.doctor().thenAccept(report -> tell(source,
                    String.join("\n", DoctorFormatter.lines(report, m()))));
            case DASHBOARD -> core.dashboard().thenAccept(nodes -> tell(source,
                    String.join("\n", DashboardFormatter.lines(nodes, m()))));
            case NETWORK -> core.network().thenAccept(report -> tell(source,
                    String.join("\n", NetworkFormatter.lines(report, m()))));
            case LANG -> {
                String arg = route.arg();
                if (arg == null || arg.isBlank()) {
                    tell(source, m().t("lang.usage",
                            "current", plugin.currentLocale(),
                            "available", String.join(", ", plugin.availableLanguages())));
                    return;
                }
                String applied;
                try {
                    applied = plugin.applyLanguage(arg);
                } catch (Exception e) {
                    tell(source, m().t("command.reload-failed", "error",
                            e.getMessage() != null ? e.getMessage() : "unknown"));
                    return;
                }
                if (applied == null) {
                    tell(source, m().t("lang.unknown",
                            "lang", arg,
                            "available", String.join(", ", plugin.availableLanguages())));
                } else {
                    // Messages were swapped inside applyLanguage — this reply
                    // is already in the newly selected language.
                    tell(source, m().t("lang.switched", "lang", applied));
                }
            }
            case TAG -> {
                if (route.arg() == null) {
                    tell(source, m().t("command.tag-usage"));
                    return;
                }
                core.tag(route.arg()).thenAccept(r -> tell(source, r.ok()
                        ? m().t("tag.created", "tag", r.tag(), "commit", r.detail())
                        : m().t("tag.failed", "detail", safe(r.detail()))));
            }
            case RESTORE -> {
                if (route.arg() == null) {
                    tell(source, m().t("command.restore-usage"));
                    return;
                }
                core.restore(route.arg()).thenAccept(r -> tell(source, r.ok()
                        ? m().t("restore.done", "ref", route.arg(),
                                "files", String.valueOf(r.files()),
                                "dir", "backups/" + r.dir().getFileName())
                        : m().t("restore.failed", "detail", safe(r.detail()))));
            }
            case LOG -> {
                int count = 10;
                if (route.arg() != null) {
                    try {
                        count = Integer.parseInt(route.arg());
                    } catch (NumberFormatException e) {
                        tell(source, m().t("command.log-count-usage"));
                        return;
                    }
                }
                count = Math.min(Math.max(count, 1), 50);
                core.log(count).thenAccept(commits -> tell(source, describeLog(commits, m())));
            }
            case LAST -> {
                BackupResult last = core.lastResult();
                tell(source, last == null
                        ? m().t("command.no-backup-yet")
                        : m().t("command.last-backup", "result", describe(last, m())));
            }
            case RELOAD -> {
                // Async: core.close() can block ~15s on an in-flight
                // backup — never on the Netty event loop. CommandSource
                // is safe to message from the completion thread.
                plugin.reloadCoreAsync().whenComplete((v, err) -> {
                    if (err == null) {
                        tell(source, m().t("command.reloaded"));
                        McGitCore nc = plugin.core();
                        if (nc != null) {
                            for (String line : ConfigWarnings.lines(
                                    nc.configWarnings(), m())) {
                                tell(source, line);
                            }
                        }
                    } else {
                        tell(source, m().t("command.reload-failed", "error",
                                err.getMessage() != null
                                        ? err.getMessage() : "unknown"));
                    }
                });
            }
            case TREE_HELP -> {
                tell(source, m().t("help.tree"));
                tell(source, m().t("help.tag"));
                tell(source, m().t("help.restore"));
            }
            case UNKNOWN -> tell(source, m().t("command.unknown-subcommand", "sub", route.unknown()));
        }
    }

    /**
     * {@code /mcgit backup --node/--all}: enqueue remote BACKUP tasks on the
     * shared database; results surface via each node's last-backup status.
     */
    private void remoteBackup(CommandSource source, CommandRouter.Route route) {
        McGitCore core = plugin.core();
        if (core == null) {
            return;
        }
        tell(source, m().t("command.dispatching-backup"));
        String who = source instanceof Player p ? p.getUsername() : "console";
        core.networkBackup(route.remote(), route.arg(), who)
                .thenAccept(report -> tell(source,
                        String.join("\n", NetworkFormatter.dispatchLines(report, m()))));
    }

    /** Shared backup kickoff for {@code backup [path]} and {@code commit -m}. */
    private void startBackup(CommandSource source, String message, String path,
                             boolean dryRun) {
        McGitCore core = plugin.core();
        if (dryRun) {
            tell(source, m().t("command.dry-run"));
            core.dryRun(path == null || path.isBlank() ? null : List.of(path))
                    .thenAccept(report -> tell(source,
                            String.join("\n", DryRunFormatter.lines(report, m()))));
            return;
        }
        tell(source, m().t("command.starting-backup"));
        CompletableFuture<BackupResult> future = core.backupNow(
                BackupTrigger.MANUAL, message,
                path == null || path.isBlank() ? null : List.of(path));
        future.thenAccept(result -> tell(source, describe(result, m())));
    }

    /** Node check where {@code mcgit.admin} satisfies every requirement. */
    private static boolean hasPermission(CommandSource source, String node) {
        return source.hasPermission(node) || source.hasPermission(McGitPermissions.ADMIN);
    }

    @Override
    public boolean hasPermission(@NotNull Invocation invocation) {
        // mcgit.admin satisfies the base gate too — admin implies every node.
        return invocation.source().hasPermission(McGitPermissions.USE)
                || invocation.source().hasPermission(McGitPermissions.ADMIN);
    }

    @Override
    public @NotNull List<String> suggest(@NotNull Invocation invocation) {
        String[] args = invocation.arguments();
        // Hierarchical shared suggestions — identical for /mcgit and every
        // alias; permission-filtered per resolved subcommand.
        // /mcgit backup --<flag> — remote-dispatch flags before path completion.
        if (args.length == 2 && args[0].equalsIgnoreCase("backup")
                && args[1].startsWith("--")
                && hasPermission(invocation.source(), McGitPermissions.BACKUP)) {
            String partial = args[1].toLowerCase(java.util.Locale.ROOT);
            return java.util.stream.Stream.of("--dry-run", "--node", "--all")
                    .filter(f -> f.startsWith(partial)).toList();
        }
        // /mcgit backup <path> — filesystem completion under the proxy root.
        if (args.length == 2 && args[0].equalsIgnoreCase("backup")
                && hasPermission(invocation.source(), McGitPermissions.BACKUP)) {
            McGitCore c = plugin.core();
            return c == null ? List.of() : c.suggestPaths(args[1]);
        }
        // /mcgit ignores <path> — same filesystem completion as backup.
        if (args.length == 2 && args[0].equalsIgnoreCase("ignores")
                && hasPermission(invocation.source(), McGitPermissions.IGNORES)) {
            McGitCore c = plugin.core();
            return c == null ? List.of() : c.suggestPaths(args[1]);
        }
        // /mcgit lang <locale> — live scan of languages/*.yml.
        if (args.length == 2 && args[0].equalsIgnoreCase("lang")
                && hasPermission(invocation.source(), McGitPermissions.LANG)) {
            return plugin.languageCompletions(args[1]);
        }
        return CommandRouter.suggest(args).stream()
                .filter(sub -> {
                    String node = McGitPermissions.requiredNode(sub);
                    return node == null
                            || hasPermission(invocation.source(), node);
                })
                .toList();
    }

    private static String describe(BackupResult r, Messages m) {
        String commit = r.commitId() != null
                ? " &8(" + r.commitId().substring(0, Math.min(7, r.commitId().length())) + ")"
                : "";
        return switch (r.status()) {
            case SUCCESS -> m.t("result.success", "commit", commit,
                    "state", r.pushed() ? m.t("result.state-pushed") : m.t("result.state-local"));
            case NOTHING_TO_COMMIT -> m.t("result.nothing");
            case PUSH_REJECTED -> m.t("result.push-rejected", "detail", safe(r.detail()));
            case ALREADY_RUNNING -> m.t("result.already-running");
            case SHUTTING_DOWN -> m.t("result.shutting-down");
            case FAILED -> m.t("result.failed", "detail", safe(r.detail()));
        };
    }

    private static String describe(RepoInfo info, Messages m) {
        return StatusFormatter.lines(info, m);
    }

    private static String describeLog(List<CommitInfo> commits, Messages m) {
        if (commits.isEmpty()) {
            return m.t("log.empty");
        }
        StringBuilder sb = new StringBuilder(m.t("log.header") + "\n");
        for (CommitInfo c : commits) {
            sb.append(m.t("log.line", "id", c.shortId(),
                    "message", c.message().lines().findFirst().orElse(""))).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private static String describeDiff(List<GitService.FileDiff> diffs, Messages m) {
        if (diffs.isEmpty()) {
            return m.t("diff.empty");
        }
        StringBuilder sb = new StringBuilder(m.t("diff.header",
                "count", String.valueOf(diffs.size())) + "\n");
        for (GitService.FileDiff d : diffs) {
            String marker = switch (d.kind()) {
                case ADDED -> "&a+";
                case DELETED -> "&c-";
                case UNTRACKED -> "&e?";
                case MODIFIED -> "&e~";
            };
            sb.append(marker).append(" &f").append(d.path());
            if (d.binary()) {
                sb.append(m.t("diff.suffix-binary"));
            } else if (d.addedLines() < 0) {
                sb.append(m.t("diff.suffix-large"));
            } else {
                sb.append(m.t("diff.suffix-count",
                        "added", String.valueOf(d.addedLines()),
                        "removed", String.valueOf(d.removedLines())));
            }
            if (d.kind() == GitService.ChangeKind.UNTRACKED) {
                sb.append(m.t("diff.suffix-untracked"));
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private static String safe(String s) {
        return s == null ? "unknown" : s;
    }
}
