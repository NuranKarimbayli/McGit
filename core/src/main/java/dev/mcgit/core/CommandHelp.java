package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Builds the localized {@code /mcgit help} output shared by all adapters.
 * Every line is a {@code languages/<locale>.yml} key so custom translations
 * automatically cover the help text.
 */
public final class CommandHelp {

    /** Subcommands shown in help and offered to tab-completion. */
    public static final List<String> SUBCOMMANDS =
            List.of("backup", "status", "log", "last", "diff", "tag", "restore",
                    "reload", "help");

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

    /**
     * Subcommand suggestions for tab-completion: {@code SUBCOMMANDS} filtered
     * by {@code partial} (case-insensitive prefix). Shared by every command
     * name/alias so {@code /mcgit}, {@code /git}, {@code /mg} and custom
     * aliases all complete identically.
     */
    public static List<String> suggest(String partial) {
        String p = partial == null ? "" : partial.toLowerCase(Locale.ROOT);
        return SUBCOMMANDS.stream().filter(s -> s.startsWith(p)).toList();
    }
}
