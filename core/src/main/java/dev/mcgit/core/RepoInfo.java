package dev.mcgit.core;

/**
 * Lightweight snapshot of repository state for status commands.
 * All fields may be null/empty if the repo is not initialized yet.
 */
public record RepoInfo(
        boolean gitInitialized,
        String branch,
        String headCommitId,
        String headCommitMessage,
        boolean remoteConfigured,
        boolean hasUncommittedChanges
) {
    public static RepoInfo empty() {
        return new RepoInfo(false, null, null, null, false, false);
    }
}
