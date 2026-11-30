package dev.mcgit.bukkit;

import dev.mcgit.core.BackupResult;
import dev.mcgit.core.CommitInfo;
import dev.mcgit.core.GitService;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.RepoInfo;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * {@code /mcgit <backup|status|last|reload>}
 *
 * backupNow() is invoked on the main thread (command dispatch guarantees this)
 * so the WorldSaver runs safely; all replies are marshalled back to the main
 * thread via the scheduler since git work completes on the mcgit-git thread.
 */
final class McGitCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS =
            List.of("backup", "status", "log", "last", "diff", "reload", "help");

    private final McGitBukkitPlugin plugin;

    McGitCommand(McGitBukkitPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        McGitCore core = plugin.core();
        if (core == null || !core.isStarted()) {
            sender.sendMessage(plugin.prefix() + "§cMcGit is not running.");
            return true;
        }

        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        String node = McGitPermissions.requiredNode(sub);
        if (node != null && !hasPermission(sender, node)) {
            sender.sendMessage(plugin.prefix() + "§cNo permission (§f" + node + "§c).");
            return true;
        }

        switch (sub) {
            case "backup" -> {
                sender.sendMessage(plugin.prefix() + "Starting backup…");
                CompletableFuture<BackupResult> future = core.backupNow();
                future.thenAccept(result -> reply(sender, describe(result)));
            }
            case "status" -> core.status().thenAccept(info -> reply(sender, describe(info)));
            case "diff" -> core.diff().thenAccept(diffs -> reply(sender, describeDiff(diffs)));
            case "log" -> {
                int count = 10;
                if (args.length > 1) {
                    try {
                        count = Integer.parseInt(args[1]);
                    } catch (NumberFormatException e) {
                        reply(sender, "§cUsage: §f/mcgit log [count]");
                        return true;
                    }
                }
                count = Math.min(Math.max(count, 1), 50);
                core.log(count).thenAccept(commits -> reply(sender, describeLog(commits)));
            }
            case "last" -> {
                BackupResult last = core.lastResult();
                reply(sender, last == null
                        ? "No backup has run yet."
                        : "Last backup: " + describe(last));
            }
            case "reload" -> {
                try {
                    plugin.reloadCore();
                    reply(sender, "McGit reloaded.");
                } catch (Exception e) {
                    reply(sender, "§cReload failed: " + e.getMessage());
                }
            }
            default -> usage(sender);
        }
        return true;
    }

    /** Node check where {@code mcgit.admin} satisfies every requirement. */
    private static boolean hasPermission(CommandSender sender, String node) {
        return sender.hasPermission(node) || sender.hasPermission(McGitPermissions.ADMIN);
    }

    private void usage(CommandSender sender) {
        sender.sendMessage(plugin.prefix() + "§7Usage: §f/mcgit <backup|status|log|last|diff|reload>");
    }

    private void reply(CommandSender sender, String message) {
        // Git callbacks run on the mcgit-git thread; Bukkit API needs main.
        Bukkit.getScheduler().runTask(plugin, () -> sender.sendMessage(plugin.prefix() + message));
    }

    private static String describe(BackupResult r) {
        String id = r.commitId() != null ? " §8(" + r.commitId().substring(0, 7) + ")" : "";
        return switch (r.status()) {
            case SUCCESS -> "§aBackup complete" + id + (r.pushed() ? " §7— pushed" : " §7— committed locally");
            case NOTHING_TO_COMMIT -> "§7Nothing to commit.";
            case PUSH_REJECTED -> "§eCommitted locally, but push rejected: §f" + safe(r.detail());
            case ALREADY_RUNNING -> "§eA backup is already running.";
            case SHUTTING_DOWN -> "§cMcGit is shutting down.";
            case FAILED -> "§cBackup failed: §f" + safe(r.detail());
        };
    }

    private static String describe(RepoInfo info) {
        if (!info.gitInitialized()) {
            return "§7No git repository yet — run §f/mcgit backup §7to initialize.";
        }
        StringBuilder sb = new StringBuilder("§7Branch: §f").append(info.branch() == null ? "(none)" : info.branch());
        if (info.headCommitId() != null) {
            sb.append("\n§7HEAD: §f").append(info.headCommitId(), 0, Math.min(7, info.headCommitId().length()))
                    .append(" §8").append(info.headCommitMessage());
        }
        sb.append("\n§7Worktree: ").append(info.hasUncommittedChanges() ? "§euncommitted changes" : "§aclean");
        sb.append("\n§7Remote: ").append(info.remoteConfigured() ? "§aconfigured" : "§enot configured");
        return sb.toString();
    }

    private static String describeLog(List<CommitInfo> commits) {
        if (commits.isEmpty()) {
            return "§7No commits yet.";
        }
        StringBuilder sb = new StringBuilder("§7Recent commits:\n");
        for (CommitInfo c : commits) {
            sb.append("§f").append(c.shortId())
                    .append(" §8").append(c.message().lines().findFirst().orElse(""))
                    .append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private static String describeDiff(List<GitService.FileDiff> diffs) {
        if (diffs.isEmpty()) {
            return "§7No uncommitted changes — worktree is clean.";
        }
        StringBuilder sb = new StringBuilder("§7Uncommitted changes (§f")
                .append(diffs.size()).append("§7):\n");
        for (GitService.FileDiff d : diffs) {
            String marker = switch (d.kind()) {
                case ADDED -> "§a+";
                case DELETED -> "§c-";
                case UNTRACKED -> "§e?";
                case MODIFIED -> "§e~";
            };
            sb.append(marker).append(" §f").append(d.path());
            if (d.binary()) {
                sb.append(" §8(binary)");
            } else if (d.addedLines() < 0) {
                sb.append(" §8(too large to diff)");
            } else {
                sb.append(" §7(+").append(d.addedLines())
                        .append(" -").append(d.removedLines()).append(')');
            }
            if (d.kind() == GitService.ChangeKind.UNTRACKED) {
                sb.append(" §8untracked");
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
        if (args.length == 1) {
            String partial = args[0].toLowerCase(Locale.ROOT);
            return SUBCOMMANDS.stream()
                    .filter(s -> s.startsWith(partial))
                    .toList();
        }
        return List.of();
    }
}
