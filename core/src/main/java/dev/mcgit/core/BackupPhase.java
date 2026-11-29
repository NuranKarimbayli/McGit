package dev.mcgit.core;

/**
 * Coarse phases of a backup run, reported to {@link BackupListener} so UIs
 * (Bukkit BossBar, future Discord embeds, etc.) can reflect progress.
 *
 * <p>Terminal phases {@link #COMPLETED}/{@link #FAILED} are emitted right
 * before {@link BackupListener#onResult(BackupResult)}.
 */
public enum BackupPhase {
    /** Worlds/player data being flushed (backend servers only). */
    SAVING_WORLDS,
    /** Repo open, branch checkout, .gitignore, staging, secret scrub. */
    STAGING,
    /** Git commit object creation. */
    COMMITTING,
    /** Network push to the remote (including recovery fetch/merge). */
    PUSHING,
    /** Terminal: commit succeeded (emitted just before {@code onResult}). */
    COMPLETED,
    /** Terminal: backup failed (emitted just before {@code onResult}). */
    FAILED
}
