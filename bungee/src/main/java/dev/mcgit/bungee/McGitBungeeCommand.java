package dev.mcgit.bungee;

import dev.mcgit.core.BackupResult;
import dev.mcgit.core.CommitInfo;
import dev.mcgit.core.GitService;
import dev.mcgit.core.McGitCore;
import dev.mcgit.core.McGitPermissions;
import dev.mcgit.core.RepoInfo;
import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.plugin.Command;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * {@code /mcgit <backup|status|last|reload>} for BungeeCord/Waterfall.
 *
 * Git callbacks complete on the mcgit-git thread; replies are hopped back
 * onto the proxy scheduler before touching the CommandSender.
 * BungeeCord's Command API has no tab-completion hook in this version.
 */
final class McGitBungeeCommand extends Command {

    private final McGitBungeePlugin plugin;

    McGitBungeeCommand(McGitBungeePlugin plugin) {
        super("mcgit");
        this.plugin = plugin;
    }

    @Override
    public void execute(CommandSender sender, String[] args) {
        McGitCore core = plugin.core();
        if (core == null || !core.isStarted()) {
            msg(sender, plugin.prefix() + "§cMcGit is not running.");
            return;
        }

        String sub = args.length == 0 ? "help" : args[0].toLowerCase();

        // Granular per-subcommand permission; mcgit.admin implies all nodes.
        String node = McGitPermissions.requiredNode(sub);
        if (node != null && !hasPermission(sender, node)) {
            msg(sender, plugin.prefix() + "§cNo permission (§f" + node + "§c).");
            return;
        }

        switch (sub) {
            case "backup" -> {
                msg(sender, plugin.prefix() + "Starting backup…");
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
                        return;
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
            default -> msg(sender,
                    plugin.prefix() + "§7Usage: §f/mcgit <backup|status|log|last|diff|reload>");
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

    /** Sends a legacy-formatted (§ codes) message via BaseComponent. */
    private static void msg(CommandSender sender, String text) {
        sender.sendMessage(TextComponent.fromLegacyText(text));
    }

    /** Marshals a message onto the proxy scheduler (git thread → safe). */
    private void reply(CommandSender sender, String message) {
        plugin.getProxy().getScheduler().schedule(plugin,
                () -> msg(sender, plugin.prefix() + message),
                0, TimeUnit.MILLISECONDS);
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
        StringBuilder sb = new StringBuilder("§7Branch: §f")
                .append(info.branch() == null ? "(none)" : info.branch());
        if (info.headCommitId() != null) {
            sb.append("\n§7HEAD: §f")
                    .append(info.headCommitId(), 0, Math.min(7, info.headCommitId().length()))
                    .append(" §8").append(info.headCommitMessage());
        }
        sb.append("\n§7Worktree: ")
                .append(info.hasUncommittedChanges() ? "§euncommitted changes" : "§aclean");
        sb.append("\n§7Remote: ")
                .append(info.remoteConfigured() ? "§aconfigured" : "§enot configured");
        return sb.toString();
    }

    private static String describeLog(java.util.List<CommitInfo> commits) {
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

    private static String describeDiff(java.util.List<GitService.FileDiff> diffs) {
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
}
