package dev.mcgit.bukkit;

import dev.mcgit.core.BackupResult;
import dev.mcgit.core.BackupTrigger;
import dev.mcgit.core.CommitInfo;
import dev.mcgit.core.ConfigWarnings;
import dev.mcgit.core.DoctorFormatter;
import dev.mcgit.core.DryRunFormatter;
import dev.mcgit.core.GitService;
import dev.mcgit.core.IgnoresFormatter;
import dev.mcgit.core.CommandHelp;
import dev.mcgit.core.DashboardFormatter;
import dev.mcgit.core.CommandRouter;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.Messages;
import dev.mcgit.core.NetworkFormatter;
import dev.mcgit.core.RepoInfo;
import dev.mcgit.core.StatusFormatter;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * {@code /mcgit <backup|status|last|reload>}
 *
 * backupNow() is invoked on the main thread (command dispatch guarantees this)
 * so the WorldSaver runs safely; all replies are marshalled back to the main
 * thread via the scheduler since git work completes on the mcgit-git thread.
 * All user-facing text comes from {@code languages/<locale>.yml} via
 * {@link Messages}; {@code &} color codes are translated to § on send.
 */
final class McGitCommand implements CommandExecutor, TabCompleter {

    private final McGitBukkitPlugin plugin;

    McGitCommand(McGitBukkitPlugin plugin) {
        this.plugin = plugin;
    }

    private Messages m() {
        return plugin.messages();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        // Base gate: plugin.yml carries no static permission so that
        // mcgit.admin satisfies mcgit.use here (admin implies every node).
        if (!hasPermission(sender, McGitPermissions.USE)) {
            tell(sender, m().t("command.no-permission", "node", McGitPermissions.USE));
            plugin.playErrorSound(sender);
            return true;
        }
        McGitCore core = plugin.core();
        if (core == null || !core.isStarted()) {
            tell(sender, m().t("command.not-running"));
            return true;
        }

        CommandRouter.Route route = CommandRouter.parse(args);

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        // route.sub() is the canonical name ("tag"/"restore" even under tree).
        String node = McGitPermissions.requiredNode(route.sub());
        if (node != null && !hasPermission(sender, node)) {
            tell(sender, m().t("command.no-permission", "node", node));
            return true;
        }

        switch (route.action()) {
            case HELP -> CommandHelp.lines(m()).forEach(line -> tell(sender, line));
            case BACKUP -> {
                if (route.remote() != null) {
                    remoteBackup(sender, route);
                } else {
                    startBackup(sender, null, route.arg(), route.dryRun());
                }
            }
            case BACKUP_USAGE -> tell(sender, route.dryRun()
                    ? m().t("command.dry-run-remote")
                    : m().t("command.backup-usage"));
            case COMMIT -> startBackup(sender, route.message(), null, route.dryRun());
            case COMMIT_USAGE -> tell(sender, m().t("command.commit-usage"));
            case STATUS -> core.status().thenAccept(info -> reply(sender, describe(info, m())));
            case DIFF -> core.diff().thenAccept(diffs -> reply(sender, describeDiff(diffs, m())));
            case IGNORES -> core.ignores(route.arg()).thenAccept(report -> reply(sender,
                    String.join("\n", IgnoresFormatter.lines(report, route.arg(), m()))));
            case DOCTOR -> core.doctor().thenAccept(report -> reply(sender,
                    String.join("\n", DoctorFormatter.lines(report, m()))));
            case DASHBOARD -> core.dashboard().thenAccept(nodes -> reply(sender,
                    String.join("\n", DashboardFormatter.lines(nodes, m()))));
            case NETWORK -> core.network().thenAccept(report -> reply(sender,
                    String.join("\n", NetworkFormatter.lines(report, m()))));
            case LANG -> {
                String arg = route.arg();
                if (arg == null || arg.isBlank()) {
                    tell(sender, m().t("lang.usage",
                            "current", plugin.currentLocale(),
                            "available", String.join(", ", plugin.availableLanguages())));
                    return true;
                }
                String applied;
                try {
                    applied = plugin.applyLanguage(arg);
                } catch (Exception e) {
                    tell(sender, m().t("command.reload-failed", "error",
                            e.getMessage() != null ? e.getMessage() : "unknown"));
                    return true;
                }
                if (applied == null) {
                    tell(sender, m().t("lang.unknown",
                            "lang", arg,
                            "available", String.join(", ", plugin.availableLanguages())));
                } else {
                    // Messages were swapped inside applyLanguage — this reply
                    // is already in the newly selected language.
                    tell(sender, m().t("lang.switched", "lang", applied));
                }
            }
            case TAG -> {
                if (route.arg() == null) {
                    tell(sender, m().t("command.tag-usage"));
                    return true;
                }
                core.tag(route.arg()).thenAccept(r -> reply(sender, r.ok()
                        ? m().t("tag.created", "tag", r.tag(), "commit", r.detail())
                        : m().t("tag.failed", "detail", safe(r.detail()))));
            }
            case RESTORE -> {
                if (route.arg() == null) {
                    tell(sender, m().t("command.restore-usage"));
                    return true;
                }
                core.restore(route.arg()).thenAccept(r -> reply(sender, r.ok()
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
                        tell(sender, m().t("command.log-count-usage"));
                        return true;
                    }
                }
                count = Math.min(Math.max(count, 1), 50);
                core.log(count).thenAccept(commits -> reply(sender, describeLog(commits, m())));
            }
            case LAST -> {
                BackupResult last = core.lastResult();
                reply(sender, last == null
                        ? m().t("command.no-backup-yet")
                        : m().t("command.last-backup", "result", describe(last, m())));
            }
            case RELOAD -> {
                // reloadCoreAsync closes the old core off-thread (it can
                // block ~15s on an in-flight backup) and rebuilds on the
                // platform thread — reply() marshals from any thread.
                plugin.reloadCoreAsync().whenComplete((v, err) -> {
                    if (err == null) {
                        reply(sender, m().t("command.reloaded"));
                        McGitCore nc = plugin.core();
                        if (nc != null) {
                            for (String line : ConfigWarnings.lines(
                                    nc.configWarnings(), m())) {
                                reply(sender, line);
                            }
                        }
                    } else {
                        reply(sender, m().t("command.reload-failed", "error",
                                err.getMessage() != null
                                        ? err.getMessage() : "unknown"));
                    }
                });
            }
            case TREE_HELP -> {
                tell(sender, m().t("help.tree"));
                tell(sender, m().t("help.tag"));
                tell(sender, m().t("help.restore"));
            }
            case UNKNOWN -> {
                tell(sender, m().t("command.unknown-subcommand", "sub", route.unknown()));
                plugin.playErrorSound(sender);
            }
        }
        return true;
    }

    /**
     * {@code /mcgit backup --node/--all}: enqueue remote BACKUP tasks on the
     * shared database. The reply lists per-node queue outcomes; actual
     * execution + results happen asynchronously on each target node.
     */
    private void remoteBackup(CommandSender sender, CommandRouter.Route route) {
        McGitCore core = plugin.core();
        if (core == null) {
            return;
        }
        tell(sender, m().t("command.dispatching-backup"));
        core.networkBackup(route.remote(), route.arg(), sender.getName())
                .thenAccept(report -> reply(sender,
                        String.join("\n", NetworkFormatter.dispatchLines(report, m()))));
    }

    /** Shared backup kickoff for {@code backup [path]} and {@code commit -m}. */
    private void startBackup(CommandSender sender, String message, String path,
                             boolean dryRun) {
        McGitCore core = plugin.core();
        if (dryRun) {
            tell(sender, m().t("command.dry-run"));
            core.dryRun(path == null || path.isBlank() ? null : List.of(path))
                    .thenAccept(report -> reply(sender,
                            String.join("\n", DryRunFormatter.lines(report, m()))));
            return;
        }
        tell(sender, m().t("command.starting-backup"));
        java.util.function.Supplier<CompletableFuture<BackupResult>> start =
                () -> core.backupNow(BackupTrigger.MANUAL, message,
                        path == null || path.isBlank() ? null : List.of(path));
        // World save + git kickoff must run on the global region thread on
        // Folia — player commands dispatch on a region thread.
        if (Sync.modern()) {
            Sync.run(plugin, () -> start.get().thenAccept(
                    result -> reply(sender, describe(result, m()))));
        } else {
            start.get().thenAccept(result -> reply(sender, describe(result, m())));
        }
    }

    /** Node check where {@code mcgit.admin} satisfies every requirement. */
    private static boolean hasPermission(CommandSender sender, String node) {
        return sender.hasPermission(node) || sender.hasPermission(McGitPermissions.ADMIN);
    }

    /** Sends a message immediately (caller already on main thread). */
    private void tell(CommandSender sender, String message) {
        sender.sendMessage(color(plugin.prefix() + message));
    }

    private void reply(CommandSender sender, String message) {
        // Git callbacks run on the mcgit-git thread; player-bound sends go
        // through the entity scheduler on Folia, global/main elsewhere.
        String text = color(plugin.prefix() + message);
        if (sender instanceof Player p) {
            Sync.forPlayer(plugin, p, () -> p.sendMessage(text));
        } else {
            Sync.run(plugin, () -> sender.sendMessage(text));
        }
    }

    /** Translates legacy {@code &} color codes to § (prefix already uses §). */
    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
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

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                                @NotNull String label, @NotNull String[] args) {
        if (!hasPermission(sender, McGitPermissions.USE)) {
            return List.of();
        }
        // /mcgit backup --<flag> — complete remote-dispatch flags before
        // falling through to filesystem path completion.
        if (args.length == 2 && args[0].equalsIgnoreCase("backup")
                && args[1].startsWith("--")
                && hasPermission(sender, McGitPermissions.BACKUP)) {
            String partial = args[1].toLowerCase(java.util.Locale.ROOT);
            return java.util.stream.Stream.of("--dry-run", "--node", "--all")
                    .filter(f -> f.startsWith(partial)).toList();
        }
        // /mcgit backup <path> — filesystem completion under the server root.
        if (args.length == 2 && args[0].equalsIgnoreCase("backup")
                && hasPermission(sender, McGitPermissions.BACKUP)) {
            McGitCore c = plugin.core();
            return c == null ? List.of() : c.suggestPaths(args[1]);
        }
        // /mcgit ignores <path> — same filesystem completion as backup.
        if (args.length == 2 && args[0].equalsIgnoreCase("ignores")
                && hasPermission(sender, McGitPermissions.IGNORES)) {
            McGitCore c = plugin.core();
            return c == null ? List.of() : c.suggestPaths(args[1]);
        }
        // /mcgit lang <locale> — live scan of languages/*.yml.
        if (args.length == 2 && args[0].equalsIgnoreCase("lang")
                && hasPermission(sender, McGitPermissions.LANG)) {
            return plugin.languageCompletions(args[1]);
        }
        // Hierarchical shared suggestions — identical for /mcgit and every
        // alias; permission-filtered per resolved subcommand (covers
        // "tree" children like tag/restore at args.length == 2).
        return CommandRouter.suggest(args).stream()
                .filter(sub -> {
                    String node = McGitPermissions.requiredNode(sub);
                    return node == null || hasPermission(sender, node);
                })
                .toList();
    }
}
