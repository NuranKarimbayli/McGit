package dev.mcgit.core;

/**
 * Lightweight snapshot of repository state for status commands.
 * All fields may be null/empty if the repo is not initialized yet.
 *
 * @param unpushedCommits commits on HEAD not reachable from the upstream
 *        tracking ref; {@code null} when no upstream ref exists
 * @param lastPushMillis epoch millis of the last known successful push;
 *        {@code null} when never pushed / unknown
 * @param gitDirBytes    total size of the {@code .git} directory in bytes
 */
public record RepoInfo(
        boolean gitInitialized,
        String branch,
        String headCommitId,
        String headCommitMessage,
        boolean remoteConfigured,
        boolean hasUncommittedChanges,
        Integer unpushedCommits,
        Long lastPushMillis,
        Long gitDirBytes
) {
    public static RepoInfo empty() {
        return new RepoInfo(false, null, null, null, false, false, null, null, null);
    }
}
