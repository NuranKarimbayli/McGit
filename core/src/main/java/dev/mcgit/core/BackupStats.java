package dev.mcgit.core;

/**
 * Diff statistics captured just before a commit: how many files changed and
 * the total inserted/deleted lines across them (post-scrub content).
 */
public record BackupStats(int filesChanged, int insertions, int deletions) {

    public static final BackupStats EMPTY = new BackupStats(0, 0, 0);
}
