package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Renders a {@link McGitCore.DryRunReport} ({@code /mcgit backup
 * --dry-run}) into localized chat lines shared by all adapters. Reuses the
 * same {@code diff.*} marker/suffix keys as {@code /mcgit diff}.
 */
public final class DryRunFormatter {

    /** Max file lines shown — the summary still reports the true total. */
    private static final int MAX_FILES = 15;

    private DryRunFormatter() {
    }

    public static List<String> lines(McGitCore.DryRunReport r, Messages m) {
        if (r == null) {
            return List.of(m.t("dryrun.failed", "error", "unknown"));
        }
        if (!r.repoExists()) {
            return List.of(m.t("dryrun.no-repo"));
        }
        if (r.error() != null) {
            return List.of(m.t("dryrun.failed", "error", r.error()));
        }
        List<String> out = new ArrayList<>();
        out.add(m.t("dryrun.header"));
        if (r.filesChanged() == 0) {
            out.add(m.t("dryrun.clean"));
            return out;
        }
        out.add(m.t("dryrun.summary",
                "files", String.valueOf(r.filesChanged()),
                "added", String.valueOf(r.addedLines()),
                "removed", String.valueOf(r.removedLines()),
                "redacted", String.valueOf(r.redactedValues())));
        out.add(m.t("dryrun.files-header"));
        int shown = 0;
        for (GitService.FileDiff d : r.diffs()) {
            if (shown >= MAX_FILES) {
                out.add(m.t("dryrun.more",
                        "count", String.valueOf(r.diffs().size() - MAX_FILES)));
                break;
            }
            shown++;
            String marker = switch (d.kind()) {
                case ADDED -> "&a+";
                case DELETED -> "&c-";
                case UNTRACKED -> "&e?";
                case MODIFIED -> "&e~";
            };
            StringBuilder line = new StringBuilder(marker).append(" &f").append(d.path());
            if (d.binary()) {
                line.append(m.t("diff.suffix-binary"));
            } else if (d.addedLines() < 0) {
                line.append(m.t("diff.suffix-large"));
            } else {
                line.append(m.t("diff.suffix-count",
                        "added", String.valueOf(d.addedLines()),
                        "removed", String.valueOf(d.removedLines())));
            }
            if (d.kind() == GitService.ChangeKind.UNTRACKED) {
                line.append(m.t("diff.suffix-untracked"));
            }
            out.add(line.toString());
        }
        return out;
    }
}
