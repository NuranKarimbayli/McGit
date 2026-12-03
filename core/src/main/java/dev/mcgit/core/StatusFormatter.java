package dev.mcgit.core;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Renders {@code /mcgit status} output from a {@link RepoInfo} snapshot.
 * Shared by all adapters — add new status fields here, not per-platform.
 */
public final class StatusFormatter {

    private static final DateTimeFormatter ABSOLUTE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private StatusFormatter() {
    }

    /** Localized multi-line status text; {@code &} color codes included. */
    public static String lines(RepoInfo info, Messages m) {
        if (!info.gitInitialized()) {
            return m.t("status.no-repo");
        }
        StringBuilder sb = new StringBuilder(m.t("status.branch",
                "branch", info.branch() == null ? "(none)" : info.branch()));
        if (info.headCommitId() != null) {
            sb.append('\n').append(m.t("status.head",
                    "commit", info.headCommitId()
                            .substring(0, Math.min(7, info.headCommitId().length())),
                    "message", info.headCommitMessage()));
        }
        sb.append('\n').append(m.t("status.worktree", "state",
                info.hasUncommittedChanges()
                        ? m.t("status.worktree-dirty") : m.t("status.worktree-clean")));
        sb.append('\n').append(m.t("status.remote", "state",
                info.remoteConfigured()
                        ? m.t("status.remote-yes") : m.t("status.remote-no")));
        sb.append('\n').append(m.t("status.unpushed", "count",
                info.unpushedCommits() != null
                        ? String.valueOf(info.unpushedCommits())
                        : m.t("status.no-upstream")));
        sb.append('\n').append(m.t("status.last-push", "time",
                info.lastPushMillis() != null
                        ? formatPushTime(info.lastPushMillis())
                        : m.t("status.last-push-never")));
        if (info.gitDirBytes() != null) {
            sb.append('\n').append(m.t("status.repo-size", "size",
                    ConsoleText.bytes(info.gitDirBytes())));
        }
        return sb.toString();
    }

    /**
     * {@code "5m ago (2026-12-03 08:50)"} style timestamp: coarse relative
     * age plus absolute local time. Future timestamps clamp to "0s ago".
     */
    static String formatPushTime(long epochMillis) {
        long secs = Math.max(0, (System.currentTimeMillis() - epochMillis) / 1000);
        String rel;
        if (secs < 60) {
            rel = secs + "s ago";
        } else if (secs < 3600) {
            rel = (secs / 60) + "m ago";
        } else if (secs < 86400) {
            rel = (secs / 3600) + "h ago";
        } else {
            rel = (secs / 86400) + "d ago";
        }
        String abs = ABSOLUTE.format(LocalDateTime.ofInstant(
                Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()));
        return rel + " (" + abs + ")";
    }
}
