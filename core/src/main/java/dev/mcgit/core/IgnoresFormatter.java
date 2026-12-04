package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Renders {@code /mcgit ignores} output from an {@link IgnoreReport}.
 * Shared by all adapters — the entry list is already pruned/capped by
 * {@link GitService#ignoredPaths}.
 */
public final class IgnoresFormatter {

    /** Max entries rendered before the "… and N more" line. */
    private static final int MAX_LINES = 20;

    private IgnoresFormatter() {
    }

    /** Localized lines; {@code &} color codes included. */
    public static List<String> lines(IgnoreReport report, String filter, Messages m) {
        if (!report.gitInitialized()) {
            return List.of(m.t("status.no-repo"));
        }
        if (!report.hasRules()) {
            return List.of(m.t("ignores.no-rules"));
        }
        List<String> entries = report.entries();
        boolean filtered = filter != null && !filter.isBlank();
        if (entries.isEmpty()) {
            return List.of(filtered
                    ? m.t("ignores.not-ignored", "path", filter.trim())
                    : m.t("ignores.empty"));
        }
        String header = filtered
                ? m.t("ignores.filter-header", "path", filter.trim(),
                        "count", String.valueOf(entries.size()))
                : m.t("ignores.header", "count", String.valueOf(entries.size()));
        List<String> out = new ArrayList<>(MAX_LINES + 2);
        out.add(header);
        int shown = Math.min(entries.size(), MAX_LINES);
        for (int i = 0; i < shown; i++) {
            out.add("&8- &f" + entries.get(i));
        }
        if (entries.size() > shown) {
            out.add(m.t("ignores.more",
                    "count", String.valueOf(entries.size() - shown)));
        }
        return out;
    }
}
