package dev.mcgit.core;

import java.util.List;

/**
 * Result of {@code /mcgit doctor} — repository health & size audit.
 *
 * @param repoExists        whether {@code .git} exists at all
 * @param gitDirBytes       total size of the {@code .git} directory
 * @param largeFiles        worktree files over the audit threshold (largest first)
 * @param unpushedCommits   commits on HEAD not on {@code origin/<branch>};
 *                          {@code null} when no upstream ref exists
 * @param remoteConfigured  whether {@code remote.origin.url} is set
 * @param branch            the configured backup branch
 */
public record DoctorReport(boolean repoExists, long gitDirBytes,
                           List<GitService.LargeFile> largeFiles,
                           Integer unpushedCommits, boolean remoteConfigured,
                           String branch) {

    public static DoctorReport noRepo() {
        return new DoctorReport(false, 0, List.of(), null, false, null);
    }
}
