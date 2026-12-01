package dev.mcgit.velocity;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import dev.mcgit.core.BackupResult;
import dev.mcgit.core.CommitInfo;
import dev.mcgit.core.GitService;
import dev.mcgit.core.CommandHelp;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.Messages;
import dev.mcgit.core.RepoInfo;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Locale;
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
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        String node = McGitPermissions.requiredNode(sub);
        if (node != null && !hasPermission(source, node)) {
            tell(source, m().t("command.no-permission", "node", node));
            return;
        }

        switch (sub) {
            case "backup" -> {
                tell(source, m().t("command.starting-backup"));
                CompletableFuture<BackupResult> future = core.backupNow();
                future.thenAccept(result -> tell(source, describe(result, m())));
            }
            case "status" -> core.status().thenAccept(info -> tell(source, describe(info, m())));
            case "diff" -> core.diff().thenAccept(diffs -> tell(source, describeDiff(diffs, m())));
            case "tag" -> {
                if (args.length < 2) {
                    tell(source, m().t("command.tag-usage"));
                    return;
                }
                String name = args[1];
                core.tag(name).thenAccept(r -> tell(source, r.ok()
                        ? m().t("tag.created", "tag", r.tag(), "commit", r.detail())
                        : m().t("tag.failed", "detail", safe(r.detail()))));
            }
            case "restore" -> {
                if (args.length < 2) {
                    tell(source, m().t("command.restore-usage"));
                    return;
                }
                String ref = args[1];
                core.restore(ref).thenAccept(r -> tell(source, r.ok()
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
                        tell(source, m().t("command.log-count-usage"));
                        return;
                    }
                }
                count = Math.min(Math.max(count, 1), 50);
                core.log(count).thenAccept(commits -> tell(source, describeLog(commits, m())));
            }
            case "last" -> {
                BackupResult last = core.lastResult();
                tell(source, last == null
                        ? m().t("command.no-backup-yet")
                        : m().t("command.last-backup", "result", describe(last, m())));
            }
            case "reload" -> {
                try {
                    plugin.reloadCore();
                    tell(source, m().t("command.reloaded"));
                } catch (Exception e) {
                    tell(source, m().t("command.reload-failed", "error",
                            e.getMessage() != null ? e.getMessage() : "unknown"));
                }
            }
            case "help" -> CommandHelp.lines(m()).forEach(line -> tell(source, line));
            default -> tell(source, m().t("command.unknown-subcommand", "sub", args[0]));
        }
    }

    /** Node check where {@code mcgit.admin} satisfies every requirement. */
    private static boolean hasPermission(CommandSource source, String node) {
        return source.hasPermission(node) || source.hasPermission(McGitPermissions.ADMIN);
    }

    @Override
    public boolean hasPermission(@NotNull Invocation invocation) {
        return invocation.source().hasPermission("mcgit.use");
    }

    @Override
    public @NotNull List<String> suggest(@NotNull Invocation invocation) {
        String[] args = invocation.arguments();
        if (args.length <= 1) {
            // Shared suggestion logic — identical for /mcgit and every alias.
            // Subcommands the sender can't run are filtered out.
            String partial = args.length == 0 ? "" : args[0];
            return CommandHelp.suggest(partial).stream()
                    .filter(sub -> {
                        String node = McGitPermissions.requiredNode(sub);
                        return node == null
                                || hasPermission(invocation.source(), node);
                    })
                    .toList();
        }
        return List.of();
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
