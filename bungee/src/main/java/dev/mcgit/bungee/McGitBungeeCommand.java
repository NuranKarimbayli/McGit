package dev.mcgit.bungee;

import dev.mcgit.core.BackupResult;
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
import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.plugin.Command;
import net.md_5.bungee.api.plugin.TabExecutor;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * {@code /mcgit <backup|status|last|reload>} for BungeeCord/Waterfall.
 *
 * Git callbacks complete on the mcgit-git thread; replies are hopped back
 * onto the proxy scheduler before touching the CommandSender.
 * BungeeCord's Command API has no tab-completion hook in this version.
 *
 * <p>All user-facing text comes from {@code languages/<locale>.yml} via
 * {@link Messages}; {@code &} color codes are translated to § on send.
 */
final class McGitBungeeCommand extends Command implements TabExecutor {

    private static final String LEGACY_CODES = "0123456789abcdefklmnor";

    private final McGitBungeePlugin plugin;

    McGitBungeeCommand(McGitBungeePlugin plugin) {
        this(plugin, "mcgit");
    }

    /** Alias instance registered under a different command name. */
    McGitBungeeCommand(McGitBungeePlugin plugin, String name) {
        super(name, "mcgit.use");
        this.plugin = plugin;
    }

    private Messages m() {
        return plugin.messages();
    }

    @Override
    public void execute(CommandSender sender, String[] args) {
        McGitCore core = plugin.core();
        if (core == null || !core.isStarted()) {
            msg(sender, m().t("command.not-running"));
            return;
        }

        CommandRouter.Route route = CommandRouter.parse(args);

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        // route.sub() is the canonical name ("tag"/"restore" even under tree).
        String node = McGitPermissions.requiredNode(route.sub());
        if (node != null && !hasPermission(sender, node)) {
            msg(sender, m().t("command.no-permission", "node", node));
            return;
        }

        switch (route.action()) {
            case HELP -> CommandHelp.lines(m()).forEach(line -> msg(sender, line));
            case BACKUP -> {
                if (route.remote() != null) {
                    remoteBackup(sender, route);
                } else {
                    startBackup(sender, null, route.arg(), route.dryRun());
                }
            }
            case BACKUP_USAGE -> msg(sender, route.dryRun()
                    ? m().t("command.dry-run-remote")
                    : m().t("command.backup-usage"));
            case COMMIT -> startBackup(sender, route.message(), null, route.dryRun());
            case COMMIT_USAGE -> msg(sender, m().t("command.commit-usage"));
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
                    msg(sender, m().t("lang.usage",
                            "current", plugin.currentLocale(),
                            "available", String.join(", ", plugin.availableLanguages())));
                    return;
                }
                String applied;
                try {
                    applied = plugin.applyLanguage(arg);
                } catch (Exception e) {
                    msg(sender, m().t("command.reload-failed", "error",
                            e.getMessage() != null ? e.getMessage() : "unknown"));
                    return;
                }
                if (applied == null) {
                    msg(sender, m().t("lang.unknown",
                            "lang", arg,
                            "available", String.join(", ", plugin.availableLanguages())));
                } else {
                    // Messages were swapped inside applyLanguage — this reply
                    // is already in the newly selected language.
                    msg(sender, m().t("lang.switched", "lang", applied));
                }
            }
            case TAG -> {
                if (route.arg() == null) {
                    msg(sender, m().t("command.tag-usage"));
                    return;
                }
                core.tag(route.arg()).thenAccept(r -> reply(sender, r.ok()
                        ? m().t("tag.created", "tag", r.tag(), "commit", r.detail())
                        : m().t("tag.failed", "detail", safe(r.detail()))));
            }
            case RESTORE -> {
                if (route.arg() == null) {
                    msg(sender, m().t("command.restore-usage"));
                    return;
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
                        reply(sender, m().t("command.log-count-usage"));
                        return;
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
                // Async: core.close() can block ~15s on an in-flight
                // backup — never on the Netty event loop.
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
                msg(sender, m().t("help.tree"));
                msg(sender, m().t("help.tag"));
                msg(sender, m().t("help.restore"));
            }
            case UNKNOWN -> msg(sender, m().t("command.unknown-subcommand", "sub", route.unknown()));
        }
    }

    /**
     * {@code /mcgit backup --node/--all}: enqueue remote BACKUP tasks on the
     * shared database; results surface via each node's last-backup status.
     */
    private void remoteBackup(CommandSender sender, CommandRouter.Route route) {
        McGitCore core = plugin.core();
        if (core == null) {
            return;
        }
        msg(sender, m().t("command.dispatching-backup"));
        core.networkBackup(route.remote(), route.arg(), sender.getName())
                .thenAccept(report -> reply(sender,
                        String.join("\n", NetworkFormatter.dispatchLines(report, m()))));
    }

    /** Shared backup kickoff for {@code backup [path]} and {@code commit -m}. */
    private void startBackup(CommandSender sender, String message, String path,
                             boolean dryRun) {
        McGitCore core = plugin.core();
        if (dryRun) {
            msg(sender, m().t("command.dry-run"));
            core.dryRun(path == null || path.isBlank() ? null : java.util.List.of(path))
                    .thenAccept(report -> reply(sender,
                            String.join("\n", DryRunFormatter.lines(report, m()))));
            return;
        }
        msg(sender, m().t("command.starting-backup"));
        CompletableFuture<BackupResult> future = core.backupNow(
                dev.mcgit.core.BackupTrigger.MANUAL, message,
                path == null || path.isBlank() ? null : java.util.List.of(path));
        future.thenAccept(result -> reply(sender, describe(result, m())));
    }

    @Override
    public boolean hasPermission(CommandSender sender) {
        // mcgit.admin satisfies the base gate too — admin implies every node.
        return sender.hasPermission(McGitPermissions.USE)
                || sender.hasPermission(McGitPermissions.ADMIN);
    }

    /** Node check where {@code mcgit.admin} satisfies every requirement. */
    private static boolean hasPermission(CommandSender sender, String node) {
        return sender.hasPermission(node) || sender.hasPermission(McGitPermissions.ADMIN);
    }

    /**
     * Tab-completion — shared {@link CommandRouter#suggest} logic,
     * identical for {@code /mcgit} and every alias, hierarchical per depth.
     * Subcommands the sender lacks permission for are filtered out.
     */
    @Override
    public Iterable<String> onTabComplete(CommandSender sender, String[] args) {
        if (!hasPermission(sender)) {
            return java.util.List.of();
        }
        // /mcgit backup --<flag> — remote-dispatch flags before path completion.
        if (args.length == 2 && args[0].equalsIgnoreCase("backup")
                && args[1].startsWith("--")
                && hasPermission(sender, McGitPermissions.BACKUP)) {
            String partial = args[1].toLowerCase(java.util.Locale.ROOT);
            return java.util.stream.Stream.of("--dry-run", "--node", "--all")
                    .filter(f -> f.startsWith(partial)).toList();
        }
        // /mcgit backup <path> — filesystem completion under the proxy root.
        if (args.length == 2 && args[0].equalsIgnoreCase("backup")
                && hasPermission(sender, McGitPermissions.BACKUP)) {
            McGitCore c = plugin.core();
            return c == null ? java.util.List.of() : c.suggestPaths(args[1]);
        }
        // /mcgit ignores <path> — same filesystem completion as backup.
        if (args.length == 2 && args[0].equalsIgnoreCase("ignores")
                && hasPermission(sender, McGitPermissions.IGNORES)) {
            McGitCore c = plugin.core();
            return c == null ? java.util.List.of() : c.suggestPaths(args[1]);
        }
        // /mcgit lang <locale> — live scan of languages/*.yml.
        if (args.length == 2 && args[0].equalsIgnoreCase("lang")
                && hasPermission(sender, McGitPermissions.LANG)) {
            return plugin.languageCompletions(args[1]);
        }
        return CommandRouter.suggest(args).stream()
                .filter(sub -> {
                    String node = McGitPermissions.requiredNode(sub);
                    return node == null || hasPermission(sender, node);
                })
                .toList();
    }

    /** Sends a legacy-formatted (&-coded) message via BaseComponent. */
    private void msg(CommandSender sender, String text) {
        sender.sendMessage(TextComponent.fromLegacyText(color(plugin.prefix() + text)));
    }

    /** Translates {@code &} legacy color codes to § (prefix already uses §). */
    static String color(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&' && i + 1 < s.length()
                    && LEGACY_CODES.indexOf(Character.toLowerCase(s.charAt(i + 1))) >= 0) {
                out.append('§').append(Character.toLowerCase(s.charAt(++i)));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Marshals a message onto the proxy scheduler (git thread → safe). */
    private void reply(CommandSender sender, String message) {
        plugin.getProxy().getScheduler().schedule(plugin,
                () -> msg(sender, message),
                0, TimeUnit.MILLISECONDS);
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

    private static String describeLog(java.util.List<CommitInfo> commits, Messages m) {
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

    private static String describeDiff(java.util.List<GitService.FileDiff> diffs, Messages m) {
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
