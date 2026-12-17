package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Platform-agnostic parser/router for the {@code /mcgit} command hierarchy.
 * All adapters delegate argument parsing and tab-completion suggestions to
 * this class so every command name/alias behaves identically.
 *
 * <p>Hierarchy:
 * <pre>
 *   /mcgit backup [path] [--dry-run]   run a backup now (optionally scoped)
 *   /mcgit backup --node &lt;name&gt; [path]   queue a backup on a remote node
 *   /mcgit backup --all [path]               queue a backup on every node
 *   /mcgit commit [-m "message"]      backup with default or custom message
 *   /mcgit status|log|last|diff       read-only inspection
 *   /mcgit ignores [path]             list .gitignore-ignored paths
 *   /mcgit doctor                     repository health &amp; size audit
 *   /mcgit dashboard                  multi-server backup status overview
 *   /mcgit network                    live cross-server node status (network.enabled)
 *   /mcgit lang &lt;locale&gt;            switch UI language (languages/*.yml)
 *   /mcgit tree tag &lt;name&gt;           named restore point at HEAD
 *   /mcgit tree restore &lt;ref&gt;        extract ref into backups/restore-ts/
 *   /mcgit reload|help
 * </pre>
 * Top-level {@code tag} and {@code restore} remain accepted as shorthand.
 */
public final class CommandRouter {

    public enum Action {
        HELP, BACKUP, COMMIT, COMMIT_USAGE, STATUS, LOG, LAST, DIFF,
        IGNORES, DOCTOR, DASHBOARD, NETWORK, LANG, TAG, RESTORE, RELOAD,
        TREE_HELP, BACKUP_USAGE, UNKNOWN
    }

    /**
     * @param action  resolved action
     * @param sub     canonical subcommand name for permission mapping
     *                ({@code "tag"}/{@code "restore"} even under {@code tree})
     * @param arg     positional argument (tag name, restore ref, log count raw)
     * @param message custom commit message for {@link Action#COMMIT}
     *                ({@code null} = use the configured template)
     * @param unknown the offending token for {@link Action#UNKNOWN}
     * @param dryRun  {@code --dry-run} was passed to backup/commit — preview
     *                changes without committing or pushing
     * @param remote  remote dispatch target for {@link Action#BACKUP}:
     *                {@code null} = local run, {@code "*"} = every node,
     *                otherwise a node name ({@code --node}/{@code --all})
     */
    public record Route(Action action, String sub, String arg,
                        String message, String unknown, boolean dryRun,
                        String remote) {
    }

    /** Flag accepted by {@code backup} and {@code commit} for a preview run. */
    private static final String DRY_RUN_FLAG = "--dry-run";
    /** Remote-dispatch flags accepted by {@code backup} (Phase 2). */
    private static final String NODE_FLAG = "--node";
    private static final String ALL_FLAG = "--all";
    /** Sentinel {@link Route#remote} value meaning "every registered node". */
    public static final String REMOTE_ALL = "*";

    private CommandRouter() {
    }

    /** Parses raw command arguments (everything after the command label). */
    public static Route parse(String[] args) {
        if (args == null || args.length == 0) {
            return new Route(Action.HELP, "help", null, null, null, false, null);
        }
        String head = args[0].toLowerCase(Locale.ROOT);

        return switch (head) {
            case "help" -> new Route(Action.HELP, "help", null, null, null, false, null);
            case "backup" -> parseBackup(args);
            case "commit" -> parseCommit(args);
            case "status" -> new Route(Action.STATUS, "status", null, null, null, false, null);
            case "log" -> new Route(Action.LOG, "log",
                    args.length > 1 ? args[1] : null, null, null, false, null);
            case "last" -> new Route(Action.LAST, "last", null, null, null, false, null);
            case "diff" -> new Route(Action.DIFF, "diff", null, null, null, false, null);
            case "ignores" -> new Route(Action.IGNORES, "ignores",
                    args.length > 1 ? join(args, 1) : null, null, null, false, null);
            case "doctor" -> new Route(Action.DOCTOR, "doctor", null, null, null, false, null);
            case "dashboard" -> new Route(Action.DASHBOARD, "dashboard", null, null, null, false, null);
            case "network" -> new Route(Action.NETWORK, "network", null, null, null, false, null);
            case "lang" -> new Route(Action.LANG, "lang",
                    args.length > 1 ? args[1] : null, null, null, false, null);
            case "reload" -> new Route(Action.RELOAD, "reload", null, null, null, false, null);
            case "tree" -> parseTree(args);
            case "tag" -> new Route(Action.TAG, "tag",
                    args.length > 1 ? args[1] : null, null, null, false, null);
            case "restore" -> new Route(Action.RESTORE, "restore",
                    args.length > 1 ? args[1] : null, null, null, false, null);
            default -> new Route(Action.UNKNOWN, head, null, null, head, false, null);
        };
    }

    /**
     * Parses {@code backup} arguments:
     * <ul>
     *   <li>{@code backup [path…]} — local backup (paths space-joined)</li>
     *   <li>{@code backup --dry-run [path…]} — local preview</li>
     *   <li>{@code backup --node <name> [path…]} — queue on one remote node</li>
     *   <li>{@code backup --node=<name> [path…]} — same, inline form</li>
     *   <li>{@code backup --all [path…]} — queue on every registered node</li>
     * </ul>
     * {@code --node} and {@code --all} are mutually exclusive;
     * {@code --dry-run} cannot be combined with a remote target (a remote
     * node cannot preview <em>this</em> server's worktree). Anything not
     * recognized as a flag stays a path token, preserving the old behavior
     * where the whole tail was the path argument.
     */
    private static Route parseBackup(String[] args) {
        boolean dry = false;
        boolean all = false;
        String node = null;
        boolean badFlags = false;
        List<String> pathTokens = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (DRY_RUN_FLAG.equalsIgnoreCase(a)
                    && (i == 1 || i == args.length - 1)) {
                dry = true;
                continue;
            }
            if (ALL_FLAG.equalsIgnoreCase(a)) {
                all = true;
                continue;
            }
            if (NODE_FLAG.equalsIgnoreCase(a)) {
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    node = args[++i];
                } else {
                    badFlags = true;
                }
                continue;
            }
            if (a.length() >= NODE_FLAG.length() + 1
                    && a.regionMatches(true, 0, NODE_FLAG + "=", 0,
                            NODE_FLAG.length() + 1)) {
                node = a.substring(NODE_FLAG.length() + 1);
                if (node.isBlank()) {
                    badFlags = true;
                }
                continue;
            }
            pathTokens.add(a);
        }
        if (badFlags || (all && node != null)) {
            return new Route(Action.BACKUP_USAGE, "backup", null, null,
                    null, dry, null);
        }
        String remote = all ? REMOTE_ALL : node;
        if (remote != null && dry) {
            // Remote nodes cannot preview this server's worktree.
            return new Route(Action.BACKUP_USAGE, "backup", null, null,
                    null, dry, null);
        }
        String paths = pathTokens.isEmpty() ? null : String.join(" ", pathTokens);
        return new Route(Action.BACKUP, "backup", paths, null, null, dry,
                remote);
    }

    private static Route parseTree(String[] args) {
        if (args.length < 2) {
            return new Route(Action.TREE_HELP, "tree", null, null, null, false, null);
        }
        String sub = args[1].toLowerCase(Locale.ROOT);
        return switch (sub) {
            case "tag" -> new Route(Action.TAG, "tag",
                    args.length > 2 ? args[2] : null, null, null, false, null);
            case "restore" -> new Route(Action.RESTORE, "restore",
                    args.length > 2 ? args[2] : null, null, null, false, null);
            default -> new Route(Action.UNKNOWN, sub, null, null, sub, false, null);
        };
    }

    /**
     * Parses {@code commit} arguments. Supported forms:
     * <ul>
     *   <li>{@code commit} — default template message</li>
     *   <li>{@code commit -m "message"} / {@code commit -m message words}</li>
     *   <li>{@code commit "message words"} / {@code commit message words}</li>
     * </ul>
     * Quotes are literal characters in Bukkit/Bungee/Velocity args, so the
     * tail is re-joined before quote stripping.
     */
    private static Route parseCommit(String[] args) {
        int flagAt = flagIndex(args, DRY_RUN_FLAG);
        boolean dry = flagAt >= 0;
        String[] rest = flagAt >= 0 ? removeAt(args, flagAt) : args;
        if (rest.length == 1) {
            return new Route(Action.COMMIT, "commit", null, null, null, dry, null);
        }
        String tail = join(rest, 1);
        String message;
        if (tail.equals("-m") || tail.startsWith("-m ")) {
            message = tail.length() > 2 ? tail.substring(3).trim() : "";
        } else if (tail.startsWith("-")) {
            return new Route(Action.COMMIT_USAGE, "commit", null, null, null, dry, null);
        } else {
            message = tail.trim();
        }
        message = unquote(message);
        if (message.isEmpty()) {
            return new Route(Action.COMMIT_USAGE, "commit", null, null, null, dry, null);
        }
        return new Route(Action.COMMIT, "commit", null, message, null, dry, null);
    }

    /**
     * Index of {@code flag} when it appears as the FIRST or LAST argument
     * after the subcommand, else -1. Boundary-only matching keeps the flag
     * from being swallowed out of a free-text commit message
     * ({@code commit -m "fix --dry-run bug"} stays a real commit) while
     * still allowing {@code backup --dry-run x} and {@code backup x
     * --dry-run}. A literal {@code --dry-run} inside a message is safe when
     * quoted — the surrounding quote chars make the token not match.
     */
    private static int flagIndex(String[] args, String flag) {
        if (args == null) {
            return -1;
        }
        for (int i = 1; i < args.length; i++) {
            if (flag.equalsIgnoreCase(args[i]) && (i == 1 || i == args.length - 1)) {
                return i;
            }
        }
        return -1;
    }

    /** Returns {@code args} without the element at {@code index}. */
    private static String[] removeAt(String[] args, int index) {
        List<String> out = new ArrayList<>(args.length - 1);
        for (int i = 0; i < args.length; i++) {
            if (i != index) {
                out.add(args[i]);
            }
        }
        return out.toArray(new String[0]);
    }

    private static String join(String[] args, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < args.length; i++) {
            if (i > from) {
                sb.append(' ');
            }
            sb.append(args[i]);
        }
        return sb.toString();
    }

    /** Strips one pair of surrounding quotes, if present. */
    static String unquote(String s) {
        if (s.length() >= 2
                && ((s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /**
     * Hierarchical tab-completion. {@code args} is the current argument
     * vector (what the user has typed so far, including the partial token).
     * Only valid next tokens at each depth are returned.
     */
    public static List<String> suggest(String[] args) {
        if (args == null || args.length == 0) {
            return CommandHelp.topLevel();
        }
        if (args.length == 1) {
            return CommandHelp.topLevel().stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase(Locale.ROOT)))
                    .toList();
        }
        // Second token: only "tree" has children worth completing.
        String head = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2 && head.equals("tree")) {
            return CommandHelp.TREE_SUBCOMMANDS.stream()
                    .filter(s -> s.startsWith(args[1].toLowerCase(Locale.ROOT)))
                    .toList();
        }
        return List.of();
    }
}
