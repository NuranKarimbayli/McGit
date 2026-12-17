package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the localized {@code /mcgit help} output shared by all adapters.
 * Every line is a {@code languages/<locale>.yml} key so custom translations
 * automatically cover the help text. The command hierarchy itself lives in
 * {@link CommandRouter}.
 */
public final class CommandHelp {

    /** Top-level subcommands (first token after the command label). */
    public static final List<String> TOP_LEVEL = List.of(
            "backup", "commit", "status", "log", "last", "diff", "ignores",
            "doctor", "dashboard", "network", "lang", "tree", "reload", "help");

    /** Children of {@code /mcgit tree} (snapshot/recovery operations). */
    public static final List<String> TREE_SUBCOMMANDS =
            List.of("tag", "restore");

    private CommandHelp() {
    }

    /** Top-level subcommand names for first-token tab-completion. */
    public static List<String> topLevel() {
        return TOP_LEVEL;
    }

    /** Ordered localized help lines (header first). */
    public static List<String> lines(Messages m) {
        List<String> out = new ArrayList<>(TOP_LEVEL.size() + 3);
        out.add(m.t("help.header"));
        for (String sub : TOP_LEVEL) {
            if (sub.equals("help")) {
                continue;
            }
            if (sub.equals("tree")) {
                out.add(m.t("help.tree"));
                for (String child : TREE_SUBCOMMANDS) {
                    out.add(m.t("help." + child));
                }
            } else {
                out.add(m.t("help." + sub));
            }
        }
        return out;
    }
}
