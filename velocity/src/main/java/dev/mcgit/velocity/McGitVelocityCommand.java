package dev.mcgit.velocity;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import dev.mcgit.core.BackupResult;
import dev.mcgit.core.CommitInfo;
import dev.mcgit.core.GitService;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.RepoInfo;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

import static dev.mcgit.velocity.McGitVelocityPlugin.PREFIX;

/**
 * {@code /mcgit <backup|status|last|reload>} for Velocity.
 *
 * Velocity executes commands off the tick loop and CommandSource is
 * thread-safe, so git callbacks can reply directly — no scheduler hop needed
 * (unlike the Bukkit adapter).
 */
final class McGitVelocityCommand implements SimpleCommand {

    private static final List<String> SUBCOMMANDS =
            List.of("backup", "status", "log", "last", "diff", "reload", "help");

    private final McGitVelocityPlugin plugin;

    McGitVelocityCommand(McGitVelocityPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(@NotNull Invocation invocation) {
        CommandSource source = invocation.source();
        McGitCore core = plugin.core();
        if (core == null || !core.isStarted()) {
            source.sendRichMessage(PREFIX + "<red>McGit is not running.");
            return;
        }

        String[] args = invocation.arguments();
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        String node = McGitPermissions.requiredNode(sub);
        if (node != null && !hasPermission(source, node)) {
            source.sendRichMessage(PREFIX + "<red>No permission (<white>" + node + "<red>).");
            return;
        }

        switch (sub) {
            case "backup" -> {
                source.sendRichMessage(PREFIX + "Starting backup…");
                CompletableFuture<BackupResult> future = core.backupNow();
                future.thenAccept(result -> source.sendRichMessage(PREFIX + describe(result)));
            }
            case "status" -> core.status().thenAccept(info ->
                    source.sendRichMessage(PREFIX + describe(info)));
            case "diff" -> core.diff().thenAccept(diffs ->
                    source.sendRichMessage(PREFIX + describeDiff(diffs)));
            case "log" -> {
                int count = 10;
                if (args.length > 1) {
                    try {
                        count = Integer.parseInt(args[1]);
                    } catch (NumberFormatException e) {
                        source.sendRichMessage(PREFIX + "<red>Usage: <white>/mcgit log [count]");
                        return;
                    }
                }
                count = Math.min(Math.max(count, 1), 50);
                core.log(count).thenAccept(commits ->
                        source.sendRichMessage(PREFIX + describeLog(commits)));
            }
            case "last" -> {
                BackupResult last = core.lastResult();
                source.sendRichMessage(PREFIX + (last == null
                        ? "No backup has run yet."
                        : "Last backup: " + describe(last)));
            }
            case "reload" -> {
                try {
                    plugin.reloadCore();
                    source.sendRichMessage(PREFIX + "McGit reloaded.");
                } catch (Exception e) {
                    source.sendRichMessage(PREFIX + "<red>Reload failed: " + e.getMessage());
                }
            }
            default -> source.sendRichMessage(
                    PREFIX + "Usage: <white>/mcgit <backup|status|log|last|diff|reload>");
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
            String partial = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
            return SUBCOMMANDS.stream().filter(s -> s.startsWith(partial)).toList();
        }
        return List.of();
    }

    private static String describe(BackupResult r) {
        String id = r.commitId() != null ? " <dark_gray>(" + r.commitId().substring(0, 7) + ")" : "";
        return switch (r.status()) {
            case SUCCESS -> "<green>Backup complete" + id
                    + (r.pushed() ? " <gray>— pushed" : " <gray>— committed locally");
            case NOTHING_TO_COMMIT -> "<gray>Nothing to commit.";
            case PUSH_REJECTED -> "<yellow>Committed locally, but push rejected: <white>" + safe(r.detail());
            case ALREADY_RUNNING -> "<yellow>A backup is already running.";
            case SHUTTING_DOWN -> "<red>McGit is shutting down.";
            case FAILED -> "<red>Backup failed: <white>" + safe(r.detail());
        };
    }

    private static String describe(RepoInfo info) {
        if (!info.gitInitialized()) {
            return "<gray>No git repository yet — run <white>/mcgit backup <gray>to initialize.";
        }
        StringBuilder sb = new StringBuilder("<gray>Branch: <white>")
                .append(info.branch() == null ? "(none)" : esc(info.branch()));
        if (info.headCommitId() != null) {
            sb.append("\n<gray>HEAD: <white>")
                    .append(info.headCommitId(), 0, Math.min(7, info.headCommitId().length()))
                    .append(" <dark_gray>").append(esc(info.headCommitMessage()));
        }
        sb.append("\n<gray>Worktree: ")
                .append(info.hasUncommittedChanges() ? "<yellow>uncommitted changes" : "<green>clean");
        sb.append("\n<gray>Remote: ")
                .append(info.remoteConfigured() ? "<green>configured" : "<red>not configured");
        return sb.toString();
    }

    private static String describeLog(List<CommitInfo> commits) {
        if (commits.isEmpty()) {
            return "<gray>No commits yet.";
        }
        StringBuilder sb = new StringBuilder("<gray>Recent commits:\n");
        for (CommitInfo c : commits) {
            sb.append("<white>").append(c.shortId())
                    .append(" <dark_gray>").append(esc(c.message().lines().findFirst().orElse("")))
                    .append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private static String describeDiff(List<GitService.FileDiff> diffs) {
        if (diffs.isEmpty()) {
            return "<gray>No uncommitted changes — worktree is clean.";
        }
        StringBuilder sb = new StringBuilder("<gray>Uncommitted changes (<white>")
                .append(diffs.size()).append("<gray>):\n");
        for (GitService.FileDiff d : diffs) {
            String marker = switch (d.kind()) {
                case ADDED -> "<green>+";
                case DELETED -> "<red>-";
                case UNTRACKED -> "<yellow>?";
                case MODIFIED -> "<yellow>~";
            };
            sb.append(marker).append(" <white>").append(esc(d.path()));
            if (d.binary()) {
                sb.append(" <dark_gray>(binary)");
            } else if (d.addedLines() < 0) {
                sb.append(" <dark_gray>(too large to diff)");
            } else {
                sb.append(" <gray>(+").append(d.addedLines())
                        .append(" -").append(d.removedLines()).append(')');
            }
            if (d.kind() == GitService.ChangeKind.UNTRACKED) {
                sb.append(" <dark_gray>untracked");
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }

    /** Escapes MiniMessage metacharacters in git-derived text (commit messages). */
    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("<", "\\<");
    }

    private static String safe(String s) {
        return s == null ? "unknown" : s;
    }
}
