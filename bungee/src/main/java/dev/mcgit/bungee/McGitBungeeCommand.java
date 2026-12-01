package dev.mcgit.bungee;

import dev.mcgit.core.BackupResult;
import dev.mcgit.core.CommitInfo;
import dev.mcgit.core.GitService;
import dev.mcgit.core.CommandHelp;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.Messages;
import dev.mcgit.core.RepoInfo;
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

        String sub = args.length == 0 ? "help" : args[0].toLowerCase();

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        String node = McGitPermissions.requiredNode(sub);
        if (node != null && !hasPermission(sender, node)) {
            msg(sender, m().t("command.no-permission", "node", node));
            return;
        }

        switch (sub) {
            case "backup" -> {
                msg(sender, m().t("command.starting-backup"));
                CompletableFuture<BackupResult> future = core.backupNow();
                future.thenAccept(result -> reply(sender, describe(result, m())));
            }
            case "status" -> core.status().thenAccept(info -> reply(sender, describe(info, m())));
            case "diff" -> core.diff().thenAccept(diffs -> reply(sender, describeDiff(diffs, m())));
            case "tag" -> {
                if (args.length < 2) {
                    msg(sender, m().t("command.tag-usage"));
                    return;
                }
                String name = args[1];
                core.tag(name).thenAccept(r -> reply(sender, r.ok()
                        ? m().t("tag.created", "tag", r.tag(), "commit", r.detail())
                        : m().t("tag.failed", "detail", safe(r.detail()))));
            }
            case "restore" -> {
                if (args.length < 2) {
                    msg(sender, m().t("command.restore-usage"));
                    return;
                }
                String ref = args[1];
                core.restore(ref).thenAccept(r -> reply(sender, r.ok()
                        ? m().t("restore.done", "ref", ref,
                                "files", String.valueOf(r.files()),
                                "dir", "backups/" + r.dir().getFileName())
                        : m().t("restore.failed", "detail", safe(r.detail()))));
            }
            case "log" -> {
                int count = 10;
                if (args.length > 1) {
                    try {
                        count = Integer.parseInt(args[1]);
                    } catch (NumberFormatException e) {
                        reply(sender, m().t("command.log-count-usage"));
                        return;
                    }
                }
                count = Math.min(Math.max(count, 1), 50);
                core.log(count).thenAccept(commits -> reply(sender, describeLog(commits, m())));
            }
            case "last" -> {
                BackupResult last = core.lastResult();
                reply(sender, last == null
                        ? m().t("command.no-backup-yet")
                        : m().t("command.last-backup", "result", describe(last, m())));
            }
            case "reload" -> {
                try {
                    plugin.reloadCore();
                    reply(sender, m().t("command.reloaded"));
                } catch (Exception e) {
                    reply(sender, m().t("command.reload-failed", "error",
                            e.getMessage() != null ? e.getMessage() : "unknown"));
                }
            }
            case "help" -> CommandHelp.lines(m()).forEach(line -> msg(sender, line));
            default -> msg(sender, m().t("command.unknown-subcommand", "sub", args[0]));
        }
    }

    @Override
    public boolean hasPermission(CommandSender sender) {
        return sender.hasPermission("mcgit.use");
    }

    /** Node check where {@code mcgit.admin} satisfies every requirement. */
    private static boolean hasPermission(CommandSender sender, String node) {
        return sender.hasPermission(node) || sender.hasPermission(McGitPermissions.ADMIN);
    }

    /**
     * Tab-completion — shared {@link CommandHelp#suggest} logic, identical
     * for {@code /mcgit} and every alias. Subcommands the sender lacks
     * permission for are filtered out.
     */
    @Override
    public Iterable<String> onTabComplete(CommandSender sender, String[] args) {
        if (args.length > 1) {
            return java.util.List.of();
        }
        String partial = args.length == 0 ? "" : args[0];
        return CommandHelp.suggest(partial).stream()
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
        if (!info.gitInitialized()) {
            return m.t("status.no-repo");
        }
        StringBuilder sb = new StringBuilder(m.t("status.branch",
                "branch", info.branch() == null ? "(none)" : info.branch()));
        if (info.headCommitId() != null) {
            sb.append('\n').append(m.t("status.head",
                    "commit", info.headCommitId().substring(0, Math.min(7, info.headCommitId().length())),
                    "message", info.headCommitMessage()));
        }
        sb.append('\n').append(m.t("status.worktree", "state",
                info.hasUncommittedChanges() ? m.t("status.worktree-dirty") : m.t("status.worktree-clean")));
        sb.append('\n').append(m.t("status.remote", "state",
                info.remoteConfigured() ? m.t("status.remote-yes") : m.t("status.remote-no")));
        return sb.toString();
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
