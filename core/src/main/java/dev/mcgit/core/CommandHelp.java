package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the localized {@code /mcgit help} output shared by all adapters.
 * Every line is a {@code languages/<locale>.yml} key so custom translations
 * automatically cover the help text.
 */
public final class CommandHelp {

    /** Subcommands shown in help and offered to tab-completion. */
    public static final List<String> SUBCOMMANDS =
            List.of("backup", "status", "log", "last", "diff", "reload", "help");

    private CommandHelp() {
    }

    /** Ordered localized help lines (header first, one line per subcommand). */
    public static List<String> lines(Messages m) {
        List<String> out = new ArrayList<>(SUBCOMMANDS.size() + 1);
        out.add(m.t("help.header"));
        for (String sub : SUBCOMMANDS) {
            if (!sub.equals("help")) {
                out.add(m.t("help." + sub));
            }
        }
        return out;
    }
}
