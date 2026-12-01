package dev.mcgit.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds the localized {@code /mcgit doctor} report shared by all adapters.
 * Every line is a {@code languages/<locale>.yml} key.
 */
public final class DoctorFormatter {

    /** GitHub blocks pushes of files over 100 MB; warns from 50 MB. */
    public static final long GITHUB_LIMIT_BYTES = 100L * 1024 * 1024;

    private DoctorFormatter() {
    }

    /** Ordered localized report lines. */
    public static List<String> lines(DoctorReport r, Messages m) {
        if (!r.repoExists()) {
            return List.of(m.t("doctor.no-repo"));
        }
        List<String> out = new ArrayList<>();
        out.add(m.t("doctor.header"));
        out.add(m.t("doctor.git-dir", "size", ConsoleText.bytes(r.gitDirBytes())));
        if (r.branch() != null) {
            out.add(m.t("status.branch", "branch", r.branch()));
        }
        out.add(m.t("status.remote", "state",
                r.remoteConfigured() ? m.t("status.remote-yes") : m.t("status.remote-no")));

        if (r.unpushedCommits() == null) {
            out.add(m.t("doctor.no-upstream",
                    "branch", r.branch() == null ? "?" : r.branch()));
        } else if (r.unpushedCommits() == 0) {
            out.add(m.t("doctor.unpushed-none"));
        } else {
            out.add(m.t("doctor.unpushed",
                    "count", String.valueOf(r.unpushedCommits())));
        }

        out.add(m.t("doctor.large-files"));
        if (r.largeFiles().isEmpty()) {
            out.add(m.t("doctor.no-large-files"));
        } else {
            for (GitService.LargeFile f : r.largeFiles()) {
                String line = m.t("doctor.large-file",
                        "file", f.path(), "size", ConsoleText.bytes(f.sizeBytes()));
                if (f.sizeBytes() > GITHUB_LIMIT_BYTES) {
                    line += m.t("doctor.over-limit");
                }
                out.add(line);
            }
        }
        return out;
    }
}
