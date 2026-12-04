package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Renders {@link McGitCore.ConfigWarning}s into localized chat lines for
 * the {@code /mcgit reload} issuer. Console logging stays English — this
 * formatter is only for player-facing output.
 */
public final class ConfigWarnings {

    /** Max warning lines shown to a player — the console gets all of them. */
    private static final int MAX_LINES = 8;

    private ConfigWarnings() {
    }

    /** Localized lines; empty when there are no warnings. */
    public static List<String> lines(List<McGitCore.ConfigWarning> warnings,
                                     Messages m) {
        if (warnings == null || warnings.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        out.add(m.t("config.warn-header"));
        int shown = 0;
        for (McGitCore.ConfigWarning w : warnings) {
            if (shown >= MAX_LINES) {
                out.add(m.t("config.warn-more",
                        "count", String.valueOf(warnings.size() - MAX_LINES)));
                break;
            }
            shown++;
            out.add(m.t("config.warn." + w.key(),
                    "arg", w.arg() == null ? "" : w.arg()));
        }
        return out;
    }
}
